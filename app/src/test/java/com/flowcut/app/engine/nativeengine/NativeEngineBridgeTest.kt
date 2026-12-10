package com.flowcut.app.engine.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeEngineBridgeTest {

    @Test
    fun featureFlag_defaultsToEnabledInNativeFirstConsolidation() {
        NativeEngineConfig.resetForTesting()
        assertTrue(NativeEngineConfig.USE_NATIVE_ENGINE)
    }

    @Test
    fun bridge_degradesGracefullyOnJvmWithoutNativeLibrary() {
        assertFalse(NativeEngineBridge.isNativeLibraryLoaded)
        val caps = NativeEngineBridge.getNativeCapabilities()
        assertFalse(caps.nativeLoaded)
        assertFalse(caps.hasFfmpeg)
        assertFalse(caps.oboeAvailable)
        assertNull(NativeEngineBridge.probeMediaMetadata(fd = 3, length = 1024L))
        assertNull(NativeEngineBridge.probeMediaMetadata(fd = -1, length = 1024L))
        NativeEngineBridge.releaseSession()
    }

    @Test
    fun nativeMediaMetadata_displayDimensionsRespectRotation() {
        val portrait = NativeMediaMetadata(
            width = 1920,
            height = 1080,
            durationUs = 15_000_000L,
            fps = 30.0f,
            rotation = 90,
            videoCodec = "video/avc",
            audioSampleRate = 48_000,
            audioChannels = 2,
            hasAudio = true,
            usedFfmpeg = false
        )
        assertEquals(1080, portrait.displayWidth)
        assertEquals(1920, portrait.displayHeight)

        val landscape = portrait.copy(rotation = 180)
        assertEquals(1920, landscape.displayWidth)
        assertEquals(1080, landscape.displayHeight)
    }
}
