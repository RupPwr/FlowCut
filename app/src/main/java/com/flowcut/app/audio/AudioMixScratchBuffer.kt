package com.flowcut.app.audio

/**
 * Pre-allocated, audio-thread-confined scratch workspace and zero-allocation DSP helpers
 * for the real-time 10 ms (480-frame stereo) audio mixing hot path.
 */
class AudioMixScratchBuffer(
    val blockSamples: Int = DEFAULT_BLOCK_SAMPLES,
    val maxScratchSamples: Int = DEFAULT_MAX_SCRATCH_SAMPLES,
) {
    init {
        require(blockSamples > 0) { "blockSamples must be positive" }
        require(maxScratchSamples >= blockSamples) { "maxScratchSamples must be >= blockSamples" }
    }

    /** Main stereo output mix bus (typically 480 frames * 2 channels = 960 floats). */
    val mainOut = FloatArray(blockSamples)

    /** Scratch buffer for decoding and mixing secondary overlay audio streams. */
    val overlayScratch = FloatArray(maxScratchSamples)

    /** Scratch buffer for synchronized audio-linked overlay streams. */
    val syncScratch = FloatArray(maxScratchSamples)

    /** Scratch buffer for crossfade / transition secondary clip audio. */
    val transitionMixScratch = FloatArray(maxScratchSamples)

    companion object {
        const val DEFAULT_BLOCK_FRAMES = 480
        const val DEFAULT_CHANNELS = 2
        const val DEFAULT_BLOCK_SAMPLES = DEFAULT_BLOCK_FRAMES * DEFAULT_CHANNELS
        const val DEFAULT_MAX_SCRATCH_SAMPLES = 4096

        /**
         * Zeroes [sampleCount] elements starting at [offset] with zero heap allocation.
         */
        fun clear(buffer: FloatArray, offset: Int = 0, sampleCount: Int = buffer.size - offset) {
            val end = (offset + sampleCount).coerceAtMost(buffer.size)
            var i = offset.coerceAtLeast(0)
            while (i < end) {
                buffer[i] = 0f
                i++
            }
        }

        /**
         * Additively mixes [sampleCount] samples from [src] into [dst] scaled by [gain].
         */
        fun mixAdditive(
            src: FloatArray,
            dst: FloatArray,
            sampleCount: Int,
            gain: Float = 1f,
            srcOffset: Int = 0,
            dstOffset: Int = 0,
        ) {
            if (sampleCount <= 0 || gain == 0f) return
            val safeCount = minOf(sampleCount, src.size - srcOffset, dst.size - dstOffset)
            if (safeCount <= 0) return
            if (gain == 1f) {
                for (i in 0 until safeCount) {
                    dst[dstOffset + i] += src[srcOffset + i]
                }
            } else {
                for (i in 0 until safeCount) {
                    dst[dstOffset + i] += src[srcOffset + i] * gain
                }
            }
        }

        /**
         * Applies a linear stereo de-click ramp in-place over the first [rampFrames] frames
         * starting at [floatOffset] in [buffer].
         */
        fun applyStereoDeclickRampIn(
            buffer: FloatArray,
            floatOffset: Int,
            totalFrames: Int,
            rampFrames: Int,
        ) {
            val count = minOf(totalFrames, rampFrames)
            if (count <= 0) return
            val invCount = 1f / count.toFloat()
            for (f in 0 until count) {
                val g = f * invCount
                val idx = floatOffset + f * 2
                if (idx + 1 < buffer.size) {
                    buffer[idx] *= g
                    buffer[idx + 1] *= g
                }
            }
        }

        /**
         * Applies a linear stereo de-click fade-out ramp in-place over the last [rampFrames]
         * frames of a [totalFrames] slice starting at [floatOffset].
         */
        fun applyStereoDeclickRampOut(
            buffer: FloatArray,
            floatOffset: Int,
            totalFrames: Int,
            rampFrames: Int,
        ) {
            val count = minOf(totalFrames, rampFrames)
            if (count <= 0) return
            val invCount = 1f / count.toFloat()
            val startFrame = totalFrames - count
            for (f in 0 until count) {
                val g = (count - 1 - f) * invCount
                val idx = floatOffset + (startFrame + f) * 2
                if (idx + 1 < buffer.size) {
                    buffer[idx] *= g
                    buffer[idx + 1] *= g
                }
            }
        }
    }
}
