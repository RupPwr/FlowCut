package com.flowcut.app

import com.flowcut.app.core.feature.Feature
import com.flowcut.app.features.image.ImageFeature
import com.flowcut.app.features.mosaic.MosaicFeature
import com.flowcut.app.features.pip.PipFeature
import com.flowcut.app.features.sticker.StickerFeature
import com.flowcut.app.features.text.TextFeature

/**
 * Central feature registration list.
 * Audio playback and mixing are owned unconditionally by FlowCut's C++20/Oboe/FFmpeg engine.
 */
val ALL_FEATURES: List<Feature> = listOf(
    TextFeature,
    StickerFeature,
    ImageFeature,
    MosaicFeature,
    PipFeature
)
