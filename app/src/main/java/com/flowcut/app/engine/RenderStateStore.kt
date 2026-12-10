package com.flowcut.app.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Single thread-safe source of truth for real-time render and audio state shared across
 * EditorViewModel, UI sheets, NativePreviewController, NativeTimelineSnapshotMapper, and NativeExportEngine.
 *
 * Centralizing these maps eliminates split-brain desynchronization between live preview,
 * audio mixing, undo/redo, draft load/reset, and offline export.
 */
object RenderStateStore {

    @Volatile
    private var _canvasAspectRatio: Float = 9f / 16f
    val canvasAspectRatio: Float get() = _canvasAspectRatio

    @Volatile
    var currentAspectRatioMode: AspectRatioMode = AspectRatioMode.RATIO_9_16

    @Volatile
    var currentLayerPlan: CompiledLayerPlan = CompiledLayerPlan.EMPTY

    @Volatile
    var isMainTrackMuted: Boolean = false

    @Volatile
    var activeAudioOverlays: List<OverlayItem> = emptyList()

    val clipTransforms = ConcurrentHashMap<String, ClipTransform>()
    val clipColorAdjusts = ConcurrentHashMap<String, ClipColorAdjust>()
    val clipBackgrounds = ConcurrentHashMap<String, ClipBackground>()
    val clipChromaKeys = ConcurrentHashMap<String, ClipChromaKey>()
    val clipAnimations = ConcurrentHashMap<String, ClipAnimation>()
    val liveFilterOverrides = ConcurrentHashMap<String, ClipFilterState>()
    val junctionTransitionTypes = ConcurrentHashMap<Int, Int>()
    val clipVolumes = ConcurrentHashMap<String, Float>()
    val overlayTextures = ConcurrentHashMap<String, Int>()

    private val stateChangeListeners = CopyOnWriteArraySet<() -> Unit>()

    fun addStateChangeListener(listener: () -> Unit) {
        stateChangeListeners.add(listener)
    }

    fun removeStateChangeListener(listener: () -> Unit) {
        stateChangeListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        for (listener in stateChangeListeners) {
            try {
                listener()
            } catch (_: Throwable) {
            }
        }
    }

    fun resolveEffectiveAspect(mode: AspectRatioMode, firstClip: Any? = null): Float {
        if (mode == AspectRatioMode.ORIGINAL) {
            if (firstClip != null) {
                val (w, h) = when (firstClip) {
                    is com.flowcut.app.model.Clip -> {
                        val rot = firstClip.rotation
                        val ew = if (rot == 90 || rot == 270) firstClip.height else firstClip.width
                        val eh = if (rot == 90 || rot == 270) firstClip.width else firstClip.height
                        ew to eh
                    }
                    is com.flowcut.app.core.model.Clip -> {
                        val rot = firstClip.rotation
                        val ew = if (rot == 90 || rot == 270) firstClip.height else firstClip.width
                        val eh = if (rot == 90 || rot == 270) firstClip.width else firstClip.height
                        ew to eh
                    }
                    else -> 0 to 0
                }
                if (w > 0 && h > 0) {
                    return w.toFloat() / h.toFloat()
                }
            }
            return 9f / 16f
        }
        return if (mode.ratioWidth > 0 && mode.ratioHeight > 0) {
            mode.ratioWidth.toFloat() / mode.ratioHeight.toFloat()
        } else if (mode.aspect > 0f) {
            mode.aspect
        } else {
            9f / 16f
        }
    }

    fun setAspectRatioMode(mode: AspectRatioMode, firstClip: Any? = null) {
        currentAspectRatioMode = mode
        val effective = resolveEffectiveAspect(mode, firstClip)
        setCanvasAspectRatio(effective)
    }

    fun setCanvasAspectRatio(aspect: Float) {
        if (aspect > 0f) {
            _canvasAspectRatio = aspect
            notifyStateChanged()
        }
    }

    fun setLayerPlan(plan: CompiledLayerPlan) {
        currentLayerPlan = plan
        notifyStateChanged()
    }

    fun setOverlayTextureId(itemId: String, texId: Int) {
        if (texId > 0) {
            overlayTextures[itemId] = texId
        } else {
            overlayTextures.remove(itemId)
        }
    }

    fun getOverlayTextureId(itemId: String): Int = overlayTextures[itemId] ?: 0

    fun clearOverlayTextures() {
        overlayTextures.clear()
    }

    fun getClipOpacity(clipId: String?): Float {
        if (clipId == null) return 1.0f
        return getClipTransform(clipId).opacity
    }

    fun setClipOpacity(clipId: String, opacity: Float) {
        val t = getClipTransform(clipId)
        setClipTransform(clipId, t.copy(opacity = opacity.coerceIn(0f, 1f)))
    }

    fun getClipTransform(clipId: String?): ClipTransform {
        if (clipId == null) return ClipTransform.DEFAULT
        return clipTransforms[clipId] ?: ClipTransform.DEFAULT
    }

    fun setClipTransform(clipId: String, transform: ClipTransform) {
        clipTransforms[clipId] = transform
        notifyStateChanged()
    }

    fun syncTransforms(transforms: Map<String, ClipTransform>) {
        clipTransforms.clear()
        clipTransforms.putAll(transforms)
        notifyStateChanged()
    }

    fun getClipColorAdjust(clipId: String?): ClipColorAdjust {
        if (clipId == null) return ClipColorAdjust.DEFAULT
        return clipColorAdjusts[clipId] ?: ClipColorAdjust.DEFAULT
    }

    fun setClipColorAdjust(clipId: String, adjust: ClipColorAdjust) {
        clipColorAdjusts[clipId] = adjust
        notifyStateChanged()
    }

    fun syncColorAdjusts(adjusts: Map<String, ClipColorAdjust>) {
        clipColorAdjusts.clear()
        clipColorAdjusts.putAll(adjusts)
        notifyStateChanged()
    }

    fun getClipBackground(clipId: String?): ClipBackground {
        if (clipId == null) return ClipBackground.DEFAULT
        return clipBackgrounds[clipId] ?: ClipBackground.DEFAULT
    }

    fun setClipBackground(clipId: String, bg: ClipBackground) {
        clipBackgrounds[clipId] = bg
        notifyStateChanged()
    }

    fun syncBackgrounds(bgs: Map<String, ClipBackground>) {
        clipBackgrounds.clear()
        clipBackgrounds.putAll(bgs)
        notifyStateChanged()
    }

    fun getClipChromaKey(clipId: String?): ClipChromaKey {
        if (clipId == null) return ClipChromaKey.DEFAULT
        return clipChromaKeys[clipId] ?: ClipChromaKey.DEFAULT
    }

    fun setClipChromaKey(clipId: String, chroma: ClipChromaKey) {
        clipChromaKeys[clipId] = chroma
        notifyStateChanged()
    }

    fun syncChromaKeys(chromaKeys: Map<String, ClipChromaKey>) {
        clipChromaKeys.clear()
        clipChromaKeys.putAll(chromaKeys)
        notifyStateChanged()
    }

    fun getClipAnimation(clipId: String?): ClipAnimation {
        if (clipId == null) return ClipAnimation.DEFAULT
        return clipAnimations[clipId] ?: ClipAnimation.DEFAULT
    }

    fun setClipAnimation(clipId: String, animation: ClipAnimation) {
        if (animation.isActive) {
            clipAnimations[clipId] = animation
        } else {
            clipAnimations.remove(clipId)
        }
        notifyStateChanged()
    }

    fun syncAnimations(animations: Map<String, ClipAnimation>) {
        clipAnimations.clear()
        clipAnimations.putAll(animations)
        notifyStateChanged()
    }

    fun setLiveFilterOverride(clipId: String, filter: ClipFilterState) {
        liveFilterOverrides[clipId] = filter
        notifyStateChanged()
    }

    fun clearLiveFilterOverride(clipId: String? = null) {
        if (clipId != null) {
            liveFilterOverrides.remove(clipId)
        } else {
            liveFilterOverrides.clear()
        }
        notifyStateChanged()
    }

    fun getClipFilterState(clipId: String?): ClipFilterState {
        if (clipId == null) return ClipFilterState.DEFAULT
        return liveFilterOverrides[clipId] ?: ClipFilterState.DEFAULT
    }

    fun setClipFilter(clipId: String, presetId: Int, intensity: Float) {
        val existing = getClipFilterState(clipId)
        liveFilterOverrides[clipId] = existing.copy(filterPresetId = presetId, filterIntensity = intensity)
        notifyStateChanged()
    }

    fun setClipEffect(clipId: String, presetId: Int, intensity: Float) {
        val existing = getClipFilterState(clipId)
        liveFilterOverrides[clipId] = existing.copy(effectPresetId = presetId, effectIntensity = intensity)
        notifyStateChanged()
    }

    fun resolveFilterAndEffectInto(
        clip: com.flowcut.app.core.model.Clip?,
        liveOverride: ClipFilterState? = null,
        plan: CompiledLayerPlan? = null,
        tUs: Long = 0L,
        activeLayerSet: ActiveLayerSet? = null,
        out: MutableFilterEffectOut
    ) {
        val clipId = clip?.id
        val st = liveOverride
            ?: (if (clipId != null && liveFilterOverrides.isNotEmpty()) liveFilterOverrides[clipId] else null)
            ?: clip?.renderParams?.filter
            ?: com.flowcut.app.core.model.ClipFilterParams.DEFAULT
        var filterId = st.filterPresetId
        var filterInt = st.filterIntensity
        var effectId = st.effectPresetId
        var effectInt = st.effectIntensity

        if (plan != null && plan.segments.isNotEmpty() && activeLayerSet != null) {
            val found = plan.resolveAt(tUs, activeLayerSet)
            if (found && activeLayerSet.filterCount > 0) {
                val safeFilterCount = activeLayerSet.filterCount.coerceAtMost(activeLayerSet.activeFilterIndices.size)
                for (f in 0 until safeFilterCount) {
                    val idx = activeLayerSet.activeFilterIndices[f]
                    val item = plan.items.getOrNull(idx) ?: continue
                    if (item.type == LayerType.FILTER) {
                        filterId = item.filterPresetId
                        val baseInt = if (item.filterPresetId == 0) 0f else item.filterIntensity
                        val mult = if (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0) {
                            LayerAnimationEvaluator.evaluateFilterEffectIntensityMultiplier(
                                inType = item.animInType,
                                inDurationUs = item.animInDurationUs,
                                outType = item.animOutType,
                                outDurationUs = item.animOutDurationUs,
                                loopType = item.animLoopType,
                                loopDurationUs = item.animLoopDurationUs,
                                localUs = (tUs - item.startUs).coerceIn(0L, item.durationUs),
                                layerDurationUs = item.durationUs
                            )
                        } else 1.0f
                        filterInt = baseInt * mult
                    }
                    if (item.type == LayerType.EFFECT) {
                        effectId = item.effectPresetId
                        val baseInt = if (item.effectPresetId == 0) 0f else item.effectIntensity
                        val mult = if (item.animInType > 0 || item.animOutType > 0 || item.animLoopType > 0) {
                            LayerAnimationEvaluator.evaluateFilterEffectIntensityMultiplier(
                                inType = item.animInType,
                                inDurationUs = item.animInDurationUs,
                                outType = item.animOutType,
                                outDurationUs = item.animOutDurationUs,
                                loopType = item.animLoopType,
                                loopDurationUs = item.animLoopDurationUs,
                                localUs = (tUs - item.startUs).coerceIn(0L, item.durationUs),
                                layerDurationUs = item.durationUs
                            )
                        } else 1.0f
                        effectInt = baseInt * mult
                    }
                }
            }
        } else if (activeLayerSet != null) {
            activeLayerSet.reset()
        }
        out.filterPresetId = filterId
        out.filterIntensity = filterInt
        out.effectPresetId = effectId
        out.effectIntensity = effectInt
    }

    fun resolveFilterAndEffectState(
        clip: com.flowcut.app.core.model.Clip?,
        liveOverride: ClipFilterState? = null,
        plan: CompiledLayerPlan? = null,
        tUs: Long = 0L,
        activeLayerSet: ActiveLayerSet? = null
    ): ClipFilterState {
        val out = MutableFilterEffectOut()
        resolveFilterAndEffectInto(
            clip = clip,
            liveOverride = liveOverride,
            plan = plan,
            tUs = tUs,
            activeLayerSet = activeLayerSet,
            out = out
        )
        return com.flowcut.app.core.model.ClipFilterParams(
            filterPresetId = out.filterPresetId,
            filterIntensity = out.filterIntensity,
            effectPresetId = out.effectPresetId,
            effectIntensity = out.effectIntensity
        )
    }

    fun getJunctionTransitionType(junctionIndex: Int): Int =
        junctionTransitionTypes[junctionIndex] ?: -1

    fun setJunctionTransitionType(junctionIndex: Int, type: Int) {
        if (type <= 0) {
            junctionTransitionTypes.remove(junctionIndex)
        } else {
            junctionTransitionTypes[junctionIndex] = type
        }
        notifyStateChanged()
    }

    fun syncJunctionTransitions(types: Map<Int, Int>) {
        junctionTransitionTypes.clear()
        junctionTransitionTypes.putAll(types)
        notifyStateChanged()
    }

    fun getClipVolume(clipId: String): Float = clipVolumes[clipId] ?: 1.0f

    fun setClipVolume(clipId: String, volume: Float) {
        val clamped = volume.coerceIn(0.0f, 2.0f)
        clipVolumes[clipId] = clamped
        if (clamped > 0.0001f) {
            isMainTrackMuted = false
        }
        notifyStateChanged()
    }

    fun syncVolumes(volumes: Map<String, Float>) {
        clipVolumes.clear()
        clipVolumes.putAll(volumes)
        notifyStateChanged()
    }

    fun syncAudioOverlays(overlays: List<OverlayItem>) {
        activeAudioOverlays = overlays.filter {
            (it.type == LayerType.AUDIO || it.type == LayerType.VIDEO) && it.mediaPath.isNotBlank()
        }
        notifyStateChanged()
    }

    fun hasSyncedAudioOverlays(): Boolean = activeAudioOverlays.isNotEmpty()

    /**
     * Atomically removes all per-clip render and audio metadata for a deleted or replaced clip.
     */
    fun removeClipMetadata(clipId: String) {
        clipTransforms.remove(clipId)
        clipColorAdjusts.remove(clipId)
        clipBackgrounds.remove(clipId)
        clipChromaKeys.remove(clipId)
        clipAnimations.remove(clipId)
        liveFilterOverrides.remove(clipId)
        clipVolumes.remove(clipId)
        notifyStateChanged()
    }

    /**
     * Atomically copies per-clip render and audio metadata from [sourceClipId] to [targetClipId].
     */
    fun copyClipMetadata(sourceClipId: String, targetClipId: String, overrideVolume: Float? = null) {
        clipTransforms[targetClipId] = getClipTransform(sourceClipId)
        clipColorAdjusts[targetClipId] = getClipColorAdjust(sourceClipId)
        clipBackgrounds[targetClipId] = getClipBackground(sourceClipId)
        clipChromaKeys[targetClipId] = getClipChromaKey(sourceClipId)
        val srcAnim = getClipAnimation(sourceClipId)
        if (srcAnim.isActive) {
            clipAnimations[targetClipId] = srcAnim
        } else {
            clipAnimations.remove(targetClipId)
        }
        clipVolumes[targetClipId] = (overrideVolume ?: getClipVolume(sourceClipId)).coerceIn(0.0f, 2.0f)
        notifyStateChanged()
    }

    /**
     * Atomically synchronizes all visual and audio render state in one call (used by load,
     * openExistingProject, and Undo/Redo restore).
     */
    fun syncAll(
        transforms: Map<String, ClipTransform>,
        colorAdjusts: Map<String, ClipColorAdjust>,
        backgrounds: Map<String, ClipBackground>,
        junctionTransitions: Map<Int, Int>,
        volumes: Map<String, Float>,
        mainTrackMuted: Boolean,
        layerPlan: CompiledLayerPlan,
        aspectRatioMode: AspectRatioMode,
        firstClip: Any? = null,
        chromaKeys: Map<String, ClipChromaKey> = emptyMap(),
        animations: Map<String, ClipAnimation> = emptyMap()
    ) {
        syncTransforms(transforms)
        syncColorAdjusts(colorAdjusts)
        syncBackgrounds(backgrounds)
        syncChromaKeys(chromaKeys)
        syncAnimations(animations)
        syncJunctionTransitions(junctionTransitions)
        syncVolumes(volumes)
        isMainTrackMuted = mainTrackMuted
        setLayerPlan(layerPlan)
        setAspectRatioMode(aspectRatioMode, firstClip)
    }

    fun resetAll() {
        clipTransforms.clear()
        clipColorAdjusts.clear()
        clipBackgrounds.clear()
        clipChromaKeys.clear()
        clipAnimations.clear()
        clearLiveFilterOverride()
        junctionTransitionTypes.clear()
        clipVolumes.clear()
        isMainTrackMuted = false
        activeAudioOverlays = emptyList()
        clearOverlayTextures()
        setLayerPlan(CompiledLayerPlan.EMPTY)
        setAspectRatioMode(AspectRatioMode.RATIO_9_16)
    }
}
