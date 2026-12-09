package com.flowcut.app.engine.nativeengine

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device Android instrumented test verifying all 5 layers of FlowCut's native C++20 foundation:
 * - Layer 1 & 2: C++20 TimelineGraph, TimeMap, HandleRegistry, suspend/resume state preservation
 * - Layer 3A: Mandatory LGPL FFmpeg (libavformat/libavcodec/libswresample/libavutil) + synthetic MP4 demux/decode/resample/waveform
 * - Layer 3B: Google Oboe stream open/callback + NativeMasterClock monotonicity
 * - Layer 4: NDK AMediaCodec HW probe + NativeDeviceQuirkRegistry + FFmpeg SW fallback
 * - Layer 5: Offscreen EGL 1.5 / OpenGL ES 3.0 + NativeGlCompositor shader compile & draw
 */
@RunWith(AndroidJUnit4::class)
class NativeFoundationDiagnosticsInstrumentedTest {

    @Test
    fun allFiveNativeFoundationLayersPassOnDevice() {
        assertTrue(
            "libflowcut_native.so failed to load on target device",
            NativeEngineBridge.isNativeLibraryLoaded
        )

        val report = NativeEngineBridge.runFoundationDiagnostics()
        Log.i("FlowCutPhase5Test", "NativeFoundationDiagnostics report:\n$report")
        assertTrue("Expected OVERALL: PASS but got:\n$report", report.contains("OVERALL: PASS"))
        assertTrue("Expected [LAYER 1&2] PASS in:\n$report", report.contains("[LAYER 1&2] PASS"))
        assertTrue("Expected [LAYER 3A]  PASS in:\n$report", report.contains("[LAYER 3A]  PASS"))
        assertTrue("Expected [LAYER 3B]  PASS in:\n$report", report.contains("[LAYER 3B]  PASS"))
        assertTrue("Expected [LAYER 4]   PASS in:\n$report", report.contains("[LAYER 4]   PASS"))
        assertTrue("Expected [LAYER 5]   PASS in:\n$report", report.contains("[LAYER 5]   PASS"))
    }
}
