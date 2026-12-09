# FlowCut Native Engine Migration — Phase 1 Technical Audit

> **Audit Scope:** Strictly read-only inspection of the existing FlowCut Android codebase (`app/src/main/cpp/`, `app/src/main/java/`, `app/build.gradle.kts`, `app/proguard-rules.pro`, `scripts/setup_ffmpeg_android.sh`, `AndroidManifest.xml`, `PROTECTED.txt`, and `ARCHITECTURE_RULES.md`) prior to migrating FlowCut's Beta C++ engine into the primary 5-layer native engine.

---

## 1. Existing `app/src/main/cpp` Inventory & Health Check

### 1.1 Complete Directory Tree (`app/src/main/cpp/`)

Total files: **21** (1 CMake file, 1 FFmpeg README, 10 `.h` headers, 9 `.cpp` translation units).

```text
app/src/main/cpp/
├── CMakeLists.txt
├── audio/
│   ├── NativeAudioRingBuffer.h          # Lock-free SPSC stereo float32 PCM ring buffer (131,072 frames)
│   ├── NativeAudioTrackDecoder.h        # Multi-track (max 5) audio producer header
│   ├── NativeAudioTrackDecoder.cpp      # AMediaExtractor + AMediaCodec + linear resampler (48 kHz stereo)
│   ├── NativeMasterClock.h              # Lock-free double-buffered audio/monotonic master clock
│   ├── NativeMasterClock.cpp            # Oboe-anchored timeline clock with CLOCK_MONOTONIC fallback
│   ├── NativeOboeMixer.h                # Real-time Oboe stereo float32 mixer + error callback
│   └── NativeOboeMixer.cpp              # Zero-alloc RT onAudioReady(), 5 ms de-click, cubic soft limiter
├── core/
│   ├── NativeEngine.h                   # Top-level native session facade owning all subsystems
│   └── NativeEngine.cpp                 # Session lifecycle, audio/video/GL delegation, capability query
├── gl/
│   ├── NativeGlCompositor.h             # Single-pass 5-OES compositor + capped preview FBO header
│   ├── NativeGlCompositor.cpp           # ESSL 3.00 (+ ESSL 1.00 fallback) 5-OES composite & display quad
│   ├── NativeSurfaceSlotManager.h       # Manages 5 GL_TEXTURE_EXTERNAL_OES IDs & ASurfaceTexture* handles
│   └── NativeSurfaceSlotManager.cpp     # OES frame latching, ST matrix reads, 2s diagnostic heartbeat
├── jni/
│   └── FlowCutJniBridge.cpp             # All JNI extern "C" exports for 3 Kotlin bridge objects
├── media/
│   ├── NativeMetadataProbe.h            # Header-only FD metadata probe API
│   └── NativeMetadataProbe.cpp          # Conditional libavformat probe + AMediaExtractor fallback
├── third_party/
│   └── ffmpeg/
│       └── README.md                    # Prebuilt LGPL FFmpeg layout & configure docs (NO binaries present)
└── video/
    ├── NativeDecoderPool.h              # Dynamic 1 Main + 4 PiP decoder pool header
    ├── NativeDecoderPool.cpp            # Visible-window [-200ms, +500ms] admission/eviction & HW budget
    ├── NativeVideoTrackDecoder.h        # Per-layer threaded video decoder header
    ├── NativeVideoTrackDecoder.cpp      # HW AMediaCodec + SW FFmpeg (RGBA) / SW c2.android.* fallback
    └── NativeVideoTypes.h               # NativeDecodeMode, NativeVideoLayerSpec, NativeLayerStats, policy constants
```

### 1.2 Build Configuration (`app/build.gradle.kts` & `app/src/main/cpp/CMakeLists.txt`)

| Setting | Current Value | File / Line | Migration Implication |
| :--- | :--- | :--- | :--- |
| **C++ Standard** | `-std=c++17` & `CMAKE_CXX_STANDARD 17` | `app/build.gradle.kts:28`, `CMakeLists.txt:4` | Must be upgraded to `-std=c++20` / `CMAKE_CXX_STANDARD 20` for Layer 2 pure C++20 core. |
| **CMake Version** | `3.22.1` | `app/build.gradle.kts:94`, `CMakeLists.txt:1` | Supports C++20 with NDK r26+ Clang. |
| **ABI Filters** | `arm64-v8a`, `armeabi-v7a` | `app/build.gradle.kts:23` | Both ABIs must ship matching prebuilt FFmpeg `.so` libraries. |
| **STL** | `-DANDROID_STL=c++_shared` | `app/build.gradle.kts:29` | Required for Oboe Prefab + shared C++ runtime across `.so` libraries. |
| **Visibility & Opt** | `-O2 -fvisibility=hidden` | `app/build.gradle.kts:28` | Good default; `JNIEXPORT` exports bridge symbols cleanly. |
| **Prefab** | `buildFeatures.prefab = true` | `app/build.gradle.kts:88` | Active; imports `oboe::oboe`. |
| **16 KB Page Size** | `-Wl,-z,max-page-size=16384` | `CMakeLists.txt:85`, `setup_ffmpeg_android.sh:59` | Already present for Android 15/16 16 KB page alignment on both `libflowcut_native.so` and FFmpeg build script. |
| **Linked NDK Libs** | `mediandk`, `android`, `EGL`, `GLESv3`, `log`, `oboe::oboe` | `CMakeLists.txt:12-16, 88-96` | `EGL` is already linked even though no C++ file currently calls EGL APIs. |

### 1.3 Conditional Prebuilt LGPL FFmpeg Inspection

- **Expected Paths (Verified via filesystem check):**
  - Headers & link-time `.so`: `app/src/main/cpp/third_party/ffmpeg/<ANDROID_ABI>/{include,lib}/`
  - APK runtime packaging: `app/src/main/jniLibs/<ANDROID_ABI>/lib{avformat,avcodec,avutil,swscale,swresample}.so`
  - **Current Disk State:** `app/src/main/cpp/third_party/ffmpeg/` contains **only `README.md`**. `app/src/main/jniLibs/` **does not exist**. Therefore all current builds compile with `FLOWCUT_HAS_FFMPEG=0`.
- **CMake Toggle Mechanism (`CMakeLists.txt:19-49, 68-75`):**
  - There is **no explicit CMake `-D` cache option**; toggling is purely file-existence driven.
  - Checks `EXISTS "${FFMPEG_INCLUDE_DIR}/libavformat/avformat.h"` and all 5 shared libraries (`libavformat.so`, `libavcodec.so`, `libavutil.so`, `libswscale.so`, `libswresample.so`).
  - If all 5 exist, defines `FLOWCUT_HAS_FFMPEG=1`, creates `SHARED IMPORTED` targets `ffmpeg_<comp>`, adds `${FFMPEG_INCLUDE_DIR}`, and links `${FFMPEG_TARGETS}`. Otherwise silently falls back to `FLOWCUT_HAS_FFMPEG=0`.
- **Build Helper (`scripts/setup_ffmpeg_android.sh`):**
  - Downloads FFmpeg `7.1`, cross-compiles for `arm64-v8a` & `armeabi-v7a` (API 30) with `--disable-gpl --disable-nonfree --enable-shared --disable-static --disable-everything`.
  - **CRITICAL GAP for Mandatory FFmpeg Migration:** Currently enables only `--enable-protocol=file`, `--enable-demuxer=mov,matroska,mp3,wav`, `--enable-decoder=h264,hevc,vp9,mpeg4,aac,mp3,opus,pcm_s16le`, `--enable-parser=...`, `--enable-swscale`, `--enable-swresample`. It **omits**:
    - Muxers (e.g., `--enable-muxer=mp4` / `mov`) needed for Layer 3/5 offline export muxing.
    - Bitstream filters (e.g., `--enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc`) needed to feed FFmpeg-demuxed MP4/MKV packets into NDK `AMediaCodec` Annex-B hardware decoders and mux AAC/AVC/HEVC back cleanly.
    - Encoders (e.g., `--enable-encoder=aac` for audio export, plus optional SW video fallback if desired).
    - Audio/image demuxers/decoders used by FlowCut (e.g., `flac`, `vorbis`, `m4a`/`ogg`, `png`/`mjpeg`/`webp` if image decoding moves native).
- **Exact `#if FLOWCUT_HAS_FFMPEG` Usage Across C++ Files:**
  1. `core/NativeEngine.cpp:6-8, 39, 51-53`: Reports `FLOWCUT_HAS_FFMPEG != 0` in `hasFfmpeg()` and creation log.
  2. `media/NativeMetadataProbe.cpp:14-26, 63-186, 276-283`: Implements custom `AVIOContext` (`pread`/`lseek` over `dup(fd)`) `probeWithFfmpeg()` using `libavformat`, `libavcodec`, `libavutil`. *Bug/Gap:* Includes `<libavutil/display.h>` (line 23) but never reads `AV_PKT_DATA_DISPLAYMATRIX` side data — only checks legacy `av_dict_get(st->metadata, "rotate", ...)`, which misses modern MP4 rotation matrices in FFmpeg 7.x.
  3. `video/NativeVideoTrackDecoder.cpp:18-29, 78-130, 279-300, 469-558, 572-582, 707-817`: Implements full FFmpeg SW video decode fallback (`SW_FFMPEG`) using `libavformat`, `libavcodec`, `libavutil/imgutils.h`, and `libswscale` (converting YUV→RGBA8888 and blitting via `ANativeWindow_lock` / `ANativeWindow_unlockAndPost`).
  4. `audio/NativeAudioTrackDecoder.cpp:16-26`: **DEAD INCLUDE** — conditionally includes `<libavcodec/avcodec.h>`, `<libavformat/avformat.h>`, and `<libswresample/swresample.h>`, **but zero FFmpeg or `SwrContext` calls exist anywhere in the file**. All audio decoding uses `AMediaExtractor` + `AMediaCodec` + manual linear interpolation.

### 1.4 Google Oboe Integration

- Integrated cleanly via Maven Prefab AAR: `implementation("com.google.oboe:oboe:1.9.3")` (`app/build.gradle.kts:118`) + `buildFeatures.prefab = true` (`app/build.gradle.kts:88`).
- Consumed in `CMakeLists.txt:9, 94` via `find_package(oboe REQUIRED CONFIG)` and `target_link_libraries(... oboe::oboe)`.
- No git submodule or vendored source tree; Prefab automatically supplies matching ABI headers and shared/static library artifacts.

### 1.5 Subsystem Maturity Assessment

| Subsystem | Files | Rating | Key Findings & Technical Debt |
| :--- | :--- | :---: | :--- |
| **JNI Bridge & Lifecycle** | `FlowCutJniBridge.cpp`, `NativeEngine.{h,cpp}`, `NativeEngineBridge.kt`, `NativeVideoPoolBridge.kt`, `NativePreviewLayoutMath.kt` | **PARTIAL/FRAGILE** | Clean local-ref hygiene and `::dup(fd)` isolation; JVM test safe-degrade. However: single global `sessionHandle` singleton in `NativeEngineBridge`; JNI methods scattered across 3 Kotlin objects (GL JNI sits inside `NativePreviewLayoutMath`); `NativePreviewController.release()` leaks the native session (`releaseSession()` never called) and races async `glSurfaceView.queueEvent { releaseGl() }` against synchronous `Surface`/`SurfaceTexture` teardown. |
| **MediaNDK Decoding & Surface Handling** | `NativeVideoTrackDecoder.{h,cpp}`, `NativeDecoderPool.{h,cpp}`, `NativeVideoTypes.h`, `NativeAudioTrackDecoder.{h,cpp}` | **PARTIAL/FRAGILE** | Good reverse-order teardown, dynamic visible-window admission/eviction (`[-200ms, +500ms]`), 2.5s stall watchdog, and silent HW→SW fallback. However: tied directly to `AMediaExtractor` (no FFmpeg demuxer→`AMediaCodec` bridge); `kMaxActiveMainDecoders = 1` prevents dual-main-clip prefetch and gapless clip-to-clip transitions; ignores clip trim `inUs`/`outUs` in main clips (`NativePreviewController` hardcodes `sourceInUs = 0L`, `playbackRate = 1.0f`); audio decoder has dead FFmpeg includes, naive linear resampler, no speed/pitch handling, and drops tracks past index 4 (`kMaxTracks = 5`). |
| **EGL / OpenGL ES 3.0 Renderer & Shaders** | `NativeGlCompositor.{h,cpp}`, `NativeSurfaceSlotManager.{h,cpp}` | **PARTIAL/FRAGILE** | Solid zero-GC 5-OES single-pass shader, 540p/720p FBO capping, ESSL 3.00 + ESSL 1.00 fallback, and fullscreen 2D display quad pass (avoiding `glBlitFramebuffer` OEM bugs). **Critical gap:** C++ has **zero EGL management** — it relies 100% on Java `GLSurfaceView` for `EGLDisplay`/`EGLContext`/`EGLSurface` and `eglSwapBuffers`. Only supports basic transform/crop/opacity on 5 video OES slots; zero support for filters, color adjust, transitions, chroma key, masks, blur/mosaic, backgrounds, 2D textures (text/stickers/images), or offscreen export EGL surfaces. |
| **Oboe Audio Engine & Master Clock Sync** | `NativeOboeMixer.{h,cpp}`, `NativeMasterClock.{h,cpp}`, `NativeAudioRingBuffer.h` | **SOLID** | Production-grade RT path: lock-free SPSC ring buffer, zero-alloc/zero-lock/zero-JNI `onAudioReady()`, 5 ms de-click ramp, cubic soft limiter, automatic stream reopen on routing disconnect (`onErrorAfterClose`), and double-buffered lock-free `NativeMasterClock` using `getTimestamp(CLOCK_MONOTONIC)` with seamless monotonic fallback. *(Note: producer `NativeAudioTrackDecoder` feeding it is `PARTIAL/FRAGILE`.)* |
| **Timeline State Sync (Kotlin ↔ C++)** | `NativePreviewController.kt`, `EditorScreen.kt` | **MISSING/STUB** | C++ has **no Timeline Graph or TimeMap**. `NativePreviewController` flattens legacy `model.Clip` (no `TimeMap` trim/speed/freeze) + top 4 `LayerType.VIDEO` overlays into flat specs. Every clip/overlay edit calls `releaseVideoPool()` and re-attaches all clips from scratch (violating `ARCHITECTURE_RULES.md` §3.3). Playhead sync back to Compose uses a `delay(16L)` coroutine polling `getMasterClockUs()`. |

---

## 2. Beta Toggle & Kotlin–Native Boundary Analysis

### 2.1 Beta Settings Toggle & Routing Mechanism

- **UI Toggle:** `app/src/main/java/com/flowcut/app/ui/SettingsScreen.kt:727-744` inside `VideoSettingsSubScreen`:
  - Switch labeled `"Native C++ Preview Engine (Beta)"` reading/writing `NativeEngineConfig.isNativeEngineEnabled(context)` / `setNativeEngineEnabled(context, enabled)`.
- **Flag Store:** `app/src/main/java/com/flowcut/app/engine/nativeengine/NativeEngineConfig.kt`:
  - `SharedPreferences` file `"flowcut_native_engine_prefs"`, key `"use_native_preview_engine"`, default `false`.
  - Exposes reactive `nativeEngineEnabledFlow: StateFlow<Boolean>` and volatile `USE_NATIVE_ENGINE: Boolean`.
- **Runtime Switching / Routing Points:**
  1. `ui/EditorScreen.kt:274-302`: Initializes `NativeEngineConfig`, collects `useNativePreviewEngine`, instantiates `NativePreviewController` when `true` (else `null`), and disposes it via `DisposableEffect`.
  2. `ui/EditorScreen.kt:2931-2949`: `LaunchedEffect(useNativePreviewEngine)` suspends the legacy stack (`playbackController.pause()`, `audioEngine.clock.stop()`, `audioContributor.onPlaybackStopped()`, `frameDriver.stop()`, `previewRenderer.suspendForLifecycle()`, `previewRenderer.glSurfaceView?.onPause()`). Note that legacy `AudioEngine`, `PreviewRenderer`, and `FrameDriver` are **still instantiated** in `EditorScreen.kt:322-414` even when Beta is enabled!
  3. `ui/EditorScreen.kt:348-351, 418-433, 741-764`: Routes `PlaybackController.SeekEventListener`, `FrameDriver` scrub/fling updates, and `handlePlayPauseRequest` to `nativePreviewController` when `useNativePreviewEngineState.value == true`.
  4. `ui/EditorScreen.kt:1556-1594`:
     - Syncs `timeline.project.clips`, `currentLayerItems` (`OverlayItem`), and `targetCanvasAspect` to `nativePreviewController.syncTimeline(...)`.
     - Polls `controller.currentMasterClockMs()` every `16L` ms in a `LaunchedEffect` while playing, calling `playbackController.syncExternalClockUs(msToUs(clampedMs))` to drive the Compose timeline scrubber without violating `checkRules` Rule 3.
     - Selects `activePreviewSurfaceView = nativePreviewController?.glSurfaceView ?: previewRenderer.glSurfaceView ?: glSurfaceView` and passes it to `EditorPreviewSection` → `PreviewBox`.
  5. `ui/EditorScreenHelpers.kt:152-169`: Routes `ON_PAUSE` / `ON_STOP` / `ON_RESUME` lifecycle events to `nativePreviewController.onHostPause()` / `onHostResume()`.
  6. `editor/EditorViewModel.kt:6227-6284`: Checks `NativeEngineConfig.USE_NATIVE_ENGINE` inside `playPause()`, `pause()`, `scrubTo()`, and `seekTo()` to bypass the obsolete `PreviewEngine` reference.
  7. **Unused Native API:** `NativeEngineBridge.probeMediaMetadata(fd, length)` is implemented end-to-end in C++ and Kotlin, but has **zero callers** in `storage/ClipImporter.kt` or anywhere else in `app/src/main/java/`.

### 2.2 Kotlin–Native Bridge Classes & Contracts

| Kotlin Class / Object | Role in Boundary | JNI Methods Owned |
| :--- | :--- | :--- |
| `engine/nativeengine/NativeEngineConfig.kt` | Feature flag & `SharedPreferences` persistence (`USE_NATIVE_ENGINE`) | None |
| `engine/nativeengine/NativeEngineBridge.kt` | Loads `libflowcut_native.so`, holds singleton `sessionHandle`, exposes capabilities, metadata probe, audio tracks, and transport (`play`/`pause`/`seekTo`/`setPlaybackRate`/`getMasterClockUs`) | `nativeCreateSession`, `nativeDestroySession`, `nativeGetCapabilities`, `nativeProbeMediaMetadata`, `nativeConfigureAudioTracks`, `nativePlay`, `nativePause`, `nativeSeekTo`, `nativeSetPlaybackRate`, `nativeGetMasterClockUs`, `nativeReleaseAudio` |
| `engine/nativeengine/NativeVideoPoolBridge.kt` | Video decoder pool config, layer attach/detach (`Surface` + `NativeVideoLayerSpec`), visible window updates, layer stats | `nativeConfigureVideoPool`, `nativeAttachVideoLayer`, `nativeDetachVideoLayer`, `nativeUpdateVisibleWindow`, `nativeGetLayerStats`, `nativeReleaseVideoPool` |
| `engine/nativeengine/NativePreviewLayoutMath.kt` | Pure Kotlin aspect-fit / transform packing math (`11` floats × `5` slots) **AND** low-level GL compositor JNI bindings | `nativeInitGl`, `nativeResizeGl`, `nativeAttachSlotSurfaceTexture`, `nativeUpdateLayerTransforms`, `nativeRenderFrame`, `nativeReleaseGl`, `nativeMarkSlotFrameAvailable`, `nativeHasFirstMainFrame` |
| `engine/nativeengine/NativePreviewController.kt` | Owns Java `GLSurfaceView`, 5 `SurfaceTexture`+`Surface` pairs, `Choreographer` vsync pump, `ParcelFileDescriptor` resolution, and timeline binding | Calls above 3 bridge objects |
| `ui/PreviewBox.kt` | Aspect-locked Compose wrapper hosting any `glSurfaceView: View?` inside `AndroidView` | None (view-agnostic — accepts `SurfaceView` too!) |
| `core/playback/PlaybackController.kt` | Sole legal mutator of `playhead.timeUs`; provides `syncExternalClockUs(us)` specifically for `NativeMasterClock` mirroring | None |

### 2.3 `GLSurfaceView` vs `ANativeWindow` / `Surface` Architecture

- **Display Surface (Java-owned today):**
  - `PreviewBox.kt:37, 92` takes a generic `glSurfaceView: View?` and mounts it via `AndroidView`.
  - Both legacy (`PreviewRenderer.kt`, `PreviewEngine.kt`) and Beta C++ (`NativePreviewController.kt:87-92`) instantiate an `android.opengl.GLSurfaceView` with `setEGLContextClientVersion(3)` and `RENDERMODE_WHEN_DIRTY`.
  - **The C++ engine never receives the display `ANativeWindow`.** Java `GLSurfaceView`'s `GLThread` owns the `EGLDisplay`/`EGLContext`/`EGLSurface` and invokes `NativeGlCompositor` through `GLSurfaceView.Renderer` callbacks (`onSurfaceCreated` → `initGl`, `onSurfaceChanged` → `resizeGl`, `onDrawFrame` → `renderFrame`).
- **Decoder Output Surfaces (Bridged via JNI):**
  1. On `GLThread`, `NativeSurfaceSlotManager::onGlContextCreated()` generates 5 `GL_TEXTURE_EXTERNAL_OES` texture IDs and returns them to Kotlin.
  2. Kotlin wraps each OES texture ID in `SurfaceTexture(texId)` + `Surface(st)` (`NativePreviewController.kt:158-172`).
  3. Each `SurfaceTexture` is passed via `nativeAttachSlotSurfaceTexture` → `ASurfaceTexture_fromSurfaceTexture(env, surfaceTexture)` so C++ latches frames (`ASurfaceTexture_updateTexImage`) and reads ST transform matrices on `GLThread`.
  4. Each `Surface` is passed via `nativeAttachVideoLayer` → `ANativeWindow_fromSurface(env, surface)` so `NativeVideoTrackDecoder` configures `AMediaCodec_configure(..., window_, ...)` or locks/posts RGBA buffers from FFmpeg `libswscale`.
- **Target Layer 5 Implication:** Because `PreviewBox.kt` already accepts a generic `android.view.View?`, migrating to a C++-owned EGL render thread only requires swapping `GLSurfaceView` inside the controller for a plain `SurfaceView` whose `SurfaceHolder.Callback` passes `holder.surface` → `ANativeWindow_fromSurface()` into C++ EGL!

---

## 3. Feature Parity Matrix (Kotlin vs Existing C++ Engine)

| Editor Feature | Existing C++ Status | Evidence & Exact Gaps in `app/src/main/cpp` |
| :--- | :---: | :--- |
| **Multi-clip playback & gapless transitions between clips** | **PARTIAL** | `NativeDecoderPool` registers multiple `isMain=true` layers, but `kMaxActiveMainDecoders = 1` (`NativeVideoTypes.h:49`) evicts clip A before admitting clip B, and both bind to slot 0 `mainSurface`. Zero dual-slot prefetch or gapless cross-clip overlap. |
| **Trim, Split, Freeze frame** | **NOT IN C++** | `NativePreviewController.kt:228-238` reads `model.Clip` (no `TimeMap`), hardcodes `sourceInUs = 0L`, and ignores `isStill` freeze clips. `NativeVideoTrackDecoder` has no still-image/freeze-frame decoder or `outUs` clamping. |
| **Speed control (Clip, PiP, Audio)** | **PARTIAL** | `NativeVideoTrackDecoder::mapTimelineToSourceUs()` supports `spec_.playbackRate` for PiP video (`NativePreviewController.kt:257`), but main clips hardcode `1.0f`, `NativeMasterClock::setPlaybackRate()` is global only, and `NativeAudioTrackDecoder` has **zero speed/pitch/tempo resampling** (audio desyncs on non-1.0x clips). |
| **Text & Captions (fonts, borders, animations)** | **NOT IN C++** | `NativePreviewController` filters only `LayerType.VIDEO`. `NativeGlCompositor` only binds 5 `samplerExternalOES` textures; no `GL_TEXTURE_2D` overlay texture upload/blending or baked text/caption pass. |
| **Stickers, Video/Image PiP (crop, mask, chroma key, opacity, rotate/flip, animation)** | **PARTIAL** | Video PiP (up to 4) supports `centerX/Y`, `scaleX/Y`, `rotationRad`, `cropL/T/R/B`, and `opacity` in `NativeGlCompositor`. **Missing:** Image PiP, Stickers, Flip H/V, Masks (shape/feather), Chroma Key/Cutout, and In/Out/Combo Layer Animations. |
| **Mosaic / Blur** | **NOT IN C++** | No `GaussianBlurPipeline` or pixelation/mosaic shader pass in `NativeGlCompositor`. |
| **Filters, Effects, Color Adjustments** | **NOT IN C++** | `NativeGlCompositor` performs straight RGB sampling + alpha mix. Zero LUT/preset filter uniforms, effects, color adjustments (brightness/contrast/saturation/etc.), or canvas background fill/blur. |
| **OpenGL Transitions** | **NOT IN C++** | `NativeGlCompositor` has no 2-clip transition pass (`SLIDE`, `CIRCLE`, `ZOOM`, `FADE`, or extended `junctionTransitionTypes`). |
| **Multi-track Audio mixing, Fades, Waveform extraction** | **PARTIAL** | Oboe real-time mixer + lock-free ring buffers support up to 5 tracks with gain/mute (`NativeOboeMixer` is `SOLID`). **Missing:** Dedicated `LayerType.AUDIO` tracks (controller only attaches main + video PiP audio), >5 track/sequential clip scheduling, Fade In/Out envelopes, `libswresample`, and native waveform extraction (`WaveformService.kt` is Kotlin-only). |
| **Keyframe animations** | **NOT IN C++** | `NativePreviewController` uploads static transform snapshots only; no per-frame keyframe interpolation in C++ (or pushed per tick). |
| **Offline Export pipeline** | **NOT IN C++** | 100% Kotlin (`ExportEngine.kt`, `ExportCoordinator.kt`, `ExportService.kt`). Zero native encoder, muxer, or offscreen EGL export session exists in `app/src/main/cpp`. |

### 3.1 Existing Offline Export Pipeline Architecture (Kotlin)

To preserve 100% UX parity when replacing `ExportEngine.kt` with the Layer 5 C++ Export Compositor + FFmpeg muxer:

1. **Entry Point (`EditorScreen.kt:4533` → `EditorViewModel.startExportWithConfig` at `EditorViewModel.kt:7952-8037`):**
   - Clamps resolution via `ExportCapabilityResolver.clampExportResolution()`, pauses preview, trims `ThumbnailService` & `OverlayTextureCache`.
   - Atomically captures an immutable `ExportRenderState` (`ExportRenderState.captureFromEditor(...)` covering transforms, color adjusts, backgrounds, live filter overrides, junction transitions, volumes, mute, `CompiledLayerPlan`, chroma keys, animations) alongside `TimelineSnapshot`.
   - Probes preferred codec (`AVC`/`HEVC`) off the main thread (`Dispatchers.Default`), builds `OutputSpec` + `ExportRequest`, and calls `ExportCoordinator.start(appContext, request)`.
2. **Orchestration, Retry Ladder & `SessionGuard` (`engine/export/ExportCoordinator.kt`):**
   - Runs `ExportPreflight.check()` (free storage verification).
   - Launches `ExportService` via `ContextCompat.startForegroundService()` with an in-process `Dispatchers.IO` fallback if Android 15/16 throws `ForegroundServiceStartNotAllowedException`/`SecurityException`.
   - `ExportCoordinator.run()` releases active preview decoders (`PreviewRenderer.releaseActiveDecoders()` — **note: does NOT currently release `NativePreviewController`!**), then executes `buildAttemptPlan(requestedSpec)`:
     - Pass 1: Hardware encoders (requested codec, then alternate) at exact requested resolution & FPS.
     - Pass 2: Software-only encoders at exact requested resolution & FPS.
     - Pass 3: Low-memory software-only encoders at exact requested resolution & FPS.
     - Never silently downgrades resolution or FPS; skips HW specs excluded by `SessionGuard` (`>= 2` prior stalls/crashes) and reports HW failures to `RuntimeQuirkLearner`.
   - Exposes `StateFlow<ExportState>` and `StateFlow<ExportProgressSnapshot?>` to `EditorViewModel` / `ExportScreens.kt`.
3. **Foreground Service (`engine/export/ExportService.kt` + `AndroidManifest.xml:38-41`):**
   - Declared with `android:foregroundServiceType="dataSync|mediaProcessing"`.
   - Promotes foreground using native `Service.startForeground()` (bypassing `ServiceCompat` bitmask bug on API 35/36 via `Android16ExportCompat.foregroundServiceTypePriority()`).
   - Handles notification actions `ACTION_PAUSE`, `ACTION_RESUME`, `ACTION_CANCEL`, throttles progress notifications (`400ms`), and safely cancels on `onTimeout()` (Android 15/16 FGS timeout) and `onDestroy()`.
4. **Pause / Resume / Cancel Mechanics (`ExportCoordinator.kt:178-233`, `ExportEngine.kt:106-120, 968`):**
   - `ExportPauseGate` suspends the frame-render loop cleanly (`awaitIfPausedSuspend`) without tearing down codecs/EGL, and immediately aborts on `cancel()`.
5. **Render, Mux, Verify & `MediaStore` Handoff (`ExportEngine.kt`, `ExportVerifier.kt`, `ExportMediaStoreWriter.kt`):**
   - Decodes main video (`FrameSource`) + PiP (`ExportPipDecoderManager`), composites in EGL/GLES3 (`ExportSurfaceSession` + `ExportRotationFbo` for landscape-only 4K portrait rotation paired with `muxer.setOrientationHint(90)`), encodes video+audio with `MediaCodec`, muxes to a private temp MP4 via `MediaMuxer` (sanitizing flags via `Android16ExportCompat.sanitizeMuxerSampleFlags`).
   - Verifies integrity via `ExportVerifier.verifyFile()` before publishing.
   - Publishes atomically to `MediaStore.Video.Media` via `ExportMediaStoreWriter.publishMp4()`: inserts with `IS_PENDING = 1` (strictly writable columns via `Android16ExportCompat.mediaStoreInsertColumns`, trying `Movies/FlowCut` then `Movies`), streams with byte-level progress + cancellation check + `FileDescriptor.sync()`, flips only `IS_PENDING = 0` on completion, and deletes the pending URI on any error/cancel.

---

## 4. `checkRules` & Packaging / Device Constraints

### 4.1 Gradle `checkRules` Architectural Guard (`app/build.gradle.kts:125-213`)

Runs automatically before every `preBuild` (`tasks.matching { it.name == "preBuild" }.configureEach { dependsOn("checkRules") }`).

| Rule | Scanned Directories | Forbidden Pattern | Impact on Native Migration |
| :---: | :--- | :--- | :--- |
| **Rule 1** | `core/` | `import android.*`, `import androidx.*` (except `Immutable`/`Stable`) | `core/` must stay pure Kotlin; JNI classes cannot live in `core/`. |
| **Rule 2** | `ui/timeline/` | `LazyRow`, `LazyColumn`, `rememberScrollState`, `ScrollState`, `horizontalScroll`, `scrollable(` | Zero impact if Compose timeline stays untouched. |
| **Rule 3** | `core/`, `engine/`, `audio/`, `ui/`, `features/` (except `PlaybackController.kt`) | `\.timeUs\s*=[^=]` | Any native bridge/controller in `engine/nativeengine/` MUST NOT assign `.timeUs =`; continue using `PlaybackController.syncExternalClockUs()`. |
| **Rule 4** | `core/`, `engine/`, `audio/`, `ui/` | `Thread.sleep`, `runBlocking` | JNI bridges & controllers in `engine/nativeengine/` MUST NOT use `Thread.sleep` or `runBlocking` (even during teardown or export wait!). |
| **Rule 5** | `features/<X>/` | Importing `com.flowcut.app.features.<Y>` | Keep feature plugins isolated; route edits through commands/models. |
| **Rule 6** | `core/` | Importing `com.flowcut.app.(engine\|ui\|features\|audio)` | `core/` cannot import `engine.nativeengine.*`; bridge must depend inward on `core/`, not vice versa. |

**Protected Files (`PROTECTED.txt`):**
`core/**`, `ui/timeline/TimelineCanvas.kt`, `ui/timeline/TimelineZoomState.kt`, `ui/timeline/TimelineHitTester.kt`, `engine/FrameDriver.kt`, `engine/PreviewRenderer.kt`, `core/edit/EditorController.kt`. Keep edits out of these files unless explicitly authorized in a later phase.

### 4.2 SDK, Packaging, `jniLibs` & ProGuard/R8 Constraints

- **SDK Levels (`app/build.gradle.kts:10-16`):** `minSdk = 30` (Android 11), `targetSdk = 36` (Android 16), `compileSdk = 36`, `buildToolsVersion = "36.0.0"`. `minSdk 30` guarantees NDK `ASurfaceTexture`, `AMediaCodec` async/Sync APIs, `Surface.setFrameRate`, and Scoped Storage `IS_PENDING` without legacy API < 30 shims.
- **Packaging / `jniLibs` (`app/build.gradle.kts`):**
  - Currently **no `packaging { jniLibs { ... } }` block** exists in `app/build.gradle.kts`, and `app/src/main/jniLibs/` does not exist yet.
  - Because `targetSdk = 36`, Android 15/16 requires **uncompressed, 16 KB page-aligned `.so` libraries** (`useLegacyPackaging = false`, which is AGP 8.7 default, plus `-Wl,-z,max-page-size=16384` on all FFmpeg `.so`s and `libflowcut_native.so`).
- **ProGuard / R8 (`app/proguard-rules.pro` — active on `release` and `perf` build types):**
  - Keeps `NativeCapabilities`, `NativeMediaMetadata`, and `native <methods>` on `NativeEngineBridge`, `NativeVideoPoolBridge`, and `NativePreviewLayoutMath`.
  - **Constraint:** Every new JNI class, C++-constructed data model, or C++→Kotlin callback method (e.g., export progress/completion callbacks, native quirk events, timeline snapshot bridge) **must** have an explicit `-keep` rule in `proguard-rules.pro` or R8 will minify/strip them in `release`/`perf` APKs.

### 4.3 Existing Kotlin Device-Quirk Guards to Port into C++ `DeviceQuirkRegistry`

1. **Static Chipset / OEM / GPU Registry (`engine/perf/DeviceQuirkRegistry.kt`):**
   - Evaluates `Build.MANUFACTURER`, `BRAND`, `HARDWARE`, `BOARD`, `SOC_MODEL` (API 31+), `GL_RENDERER`, `SDK_INT` offline:
     - **MediaTek** (`mt6xxx`/`mt8xxx`/`helio`/`dimensity`, entry `mt67xx`/`helio G/P/A`, `mt6833`)
     - **Unisoc / Spreadtrum** (`unisoc`/`sprd`/`ums*`/`sc98*`/`t6xx`/`t7xx`)
     - **Qualcomm Entry** (`sdm4xx`/`sm4xxx`/`sm6115`/`sm6125`/`sm6225`/`sm6375`/`bengal`/`trinket`/`khaje`/etc.)
     - **Samsung Exynos** (`exynos 850/7870/7884/7885/7904/9610/9611/1280/1330`, `s5e*`, `universal*`)
     - **Kirin** (`kirin*`/`hi36*`/`hi62*`), **Transsion OEMs** (`tecno`, `infinix`, `itel`), **Low-end GPUs** (`PowerVR`, `Mali-G31/G52/G57 MC1`, `Adreno 50x/610`).
   - Emits deterministic flags: `isSingleVpuChipset`, `disableOperatingRateKey`, `preferSoftwarePipDecode`, `requireMacroblock16Alignment` (prevents green-bar stride corruption), and `maxSafeExportHeight` (`1080` or `1440`).
2. **Self-Learning Runtime Quirk Engine (`engine/perf/RuntimeQuirkLearner.kt` + `SessionGuard.kt`):**
   - Persists failure counters in `SharedPreferences` (threshold `>= 2` occurrences, 30-day TTL, auto-reset on `Build.FINGERPRINT` or `VERSION_CODE` change) for 8 signals: `OPERATING_RATE_CONFIGURE_FAILURE`, `MAIN_HW_DECODE_STALL`, `PIP_HW_DECODE_STALL`, `PROXY_ENCODE_ALIGNMENT_OR_STALL`, `MULTI_PIP_CONTENTION`, `SUSTAINED_SEVERE_PREVIEW_JANK`, `REPEATED_EMERGENCY_MEMORY_PRESSURE`, `HW_EXPORT_RESOLUTION_FAILURE`.
   - `SessionGuard` tracks crash/stall counts per `OutputSpec.key()` (`>= 2` excludes that HW export spec in favor of SW fallback).
3. **HDR / 10-bit Guard (`engine/media/ColorInfoCheck.kt`):**
   - Rejects/flags `dolby-vision`, `COLOR_TRANSFER_ST2084` (6), `COLOR_TRANSFER_HLG` (7), HEVC 10-bit profiles (`Main10=2`, `HDR10=4096`, `HDR10+=8192`), and AVC `High10` (16). In C++, FFmpeg's `AVCodecParameters` (`color_trc`, `profile`, `pix_fmt`) allows either deterministic tone-mapping or safe SW fallback.
4. **Secure Codec, CTU Padding & 4K Portrait Rotation Guards (`Android16ExportCompat.kt`, `ExportCapabilities.kt`):**
   - Skip `*.secure` / `*.secure.*` encoders/decoders.
   - Respect explicit crop bounds (`crop-left/right/top/bottom`) for 32/64-px CTU-padded HEVC/AVC streams.
   - Landscape-only 4K portrait silicon workaround: when `2160x3840` is rejected, encode landscape `3840x2160` + `90°` rotation blit + MP4 `90°` orientation metadata.
   - Coarse CTU `heightAlignment = 32/64` floor-alignment fallback (`2160` vs `2176` exceeding encoder max height).
5. **5-Tier RAM / 32-bit / Thermal Policies (`DeviceCapabilityMatrix.kt`, `ExportDevicePolicy.kt`):**
   - Unified `DeviceTier` (`ULTRA_LOW`, `LOW`, `MID`, `HIGH`, `FLAGSHIP`) factoring `isLowRam`, `totalRamMb`, `is64Bit`, `cpuCores`, `hwAvcDecInstances`, `mediaPerfClass`, and `isSingleVpu` to cap preview FBO (`540p` vs `720p`), overlay texture MB (`12–128 MB`), concurrent HW decoders, and thermal pacing.

---

## 5. Conflict Hotspots & Top 5 Technical Risks

### Risk 1: Mandatory FFmpeg Binary, SONAME & Configure-Flag Gaps
- **Hotspot:** `CMakeLists.txt:18-49`, `scripts/setup_ffmpeg_android.sh:60-76`, missing `app/src/main/jniLibs/`.
- **Why it breaks builds/runtime:**
  1. Zero FFmpeg binaries exist in the repo today; removing the `FLOWCUT_HAS_FFMPEG=0` fallback before provisioning both `arm64-v8a` and `armeabi-v7a` prebuilts will immediately break Gradle native builds.
  2. Standard FFmpeg `--enable-shared` builds embed **versioned SONAMEs** (e.g., `libavformat.so.61`), which Android's dynamic linker rejects at runtime (`UnsatisfiedLinkError: dlopen failed: library "libavformat.so.61" not found`) unless FFmpeg's `SLIBNAME_WITH_MAJOR` / `SHFLAGS` are patched to unversioned `lib<name>.so` SONAMEs in `setup_ffmpeg_android.sh`.
  3. `setup_ffmpeg_android.sh` currently uses `--disable-everything` and **does not enable** MP4/MOV muxers, AAC encoder, or H.264/HEVC Annex-B bitstream filters (`h264_mp4toannexb`, `hevc_mp4toannexb`, `aac_adtstoasc`) required to replace `AMediaExtractor` and `MediaMuxer`.
  4. Both `app/build.gradle.kts` (`-std=c++17`) and `CMakeLists.txt` (`CMAKE_CXX_STANDARD 17`) must be upgraded to C++20 in lockstep.

### Risk 2: Dual Kotlin Data Models & Global `RenderStateStore` Split-Brain
- **Hotspot:** `model/Project.kt` vs `core/model/Project.kt` + `core/model/Clip.kt` (`TimeMap`) + `engine/RenderStateStore.kt` + `NativePreviewController.kt:210-279`.
- **Why it causes regressions:**
  - Two distinct `Clip` / `Project` models exist in Kotlin (`com.flowcut.app.model.Clip` has no `TimeMap`; `com.flowcut.app.core.model.Clip` has `TimeMap`), while transforms, filters, color adjusts, chroma keys, backgrounds, animations, transitions, and overlays live in `RenderStateStore` / `EditorViewModel` maps (only unified during export via `ExportRenderState`).
  - Today `NativePreviewController` reads only `model.Clip` + `OverlayItem` (ignoring trims, speed, stills, transitions, and all `RenderStateStore` state) and tears down the entire `NativeDecoderPool` on every edit (`releaseVideoPool()`).
  - Migrating to a C++20 Timeline Graph requires a single versioned immutable snapshot serializer combining `TimelineSnapshot` (`core/model` + `TimeMap`) AND `ExportRenderState` (visual/audio params + compiled layers) with incremental diff updates in C++.

### Risk 3: Java `GLSurfaceView` Ownership vs Unified C++ EGL Thread & Singleton Session Handle
- **Hotspot:** `NativePreviewController.kt:56-92, 138-150`, `NativeEngineBridge.kt:83`, `NativeGlCompositor.cpp`, `NativeSurfaceSlotManager.cpp`.
- **Why it causes crashes/black frames:**
  - `NativeGlCompositor` has no EGL lifecycle of its own; it depends on Java `GLSurfaceView`'s `GLThread` and Java `SurfaceTexture`. Running offline Export inside the same C++ compositor requires C++-owned EGL contexts (window surface for preview `ANativeWindow`, offscreen encoder input surface from `AMediaCodec_createInputSurface` for export).
  - `NativePreviewController.release()` currently queues `releaseGl()` asynchronously onto `GLThread` while immediately releasing Java `Surface` and `SurfaceTexture` objects on the calling thread — a use-after-free / EGL context-loss race.
  - `NativeEngineBridge` stores a single process-wide `sessionHandle: Long` and `NativePreviewController.release()` never calls `releaseSession()`. Preview and Export sessions must hold independent native handles (or explicit preview-suspend/export-acquire handoff) so starting an export cleanly releases preview VPU slots (note: `ExportCoordinator.run()` currently only pauses `PreviewRenderer`, NOT `NativePreviewController`!).

### Risk 4: Audio Decoder Structural Debt & Multi-Clip Desync
- **Hotspot:** `audio/NativeAudioTrackDecoder.cpp` (`kMaxTracks = 5`, dead FFmpeg includes, linear resampler, no speed/fade support).
- **Why it causes regressions:**
  - `NativeAudioTrackDecoder` caps total configured specs at 5 (`kMaxTracks = 5`). In a project with 6+ sequential main video clips (or main clips + PiPs + BGM `LayerType.AUDIO` tracks), tracks beyond slot 4 are silently truncated in `NativeAudioTrackSpec.sanitizeTrackList()` and `FlowCutJniBridge.cpp:194`!
  - Audio tracks must be scheduled dynamically by the C++20 Timeline Graph's active window (like `NativeDecoderPool`), decoded via `libavformat` + `libavcodec`, resampled with `libswresample` (replacing naive linear interpolation), and support per-clip `playbackRate` (time-stretch/resample), Fade In/Out envelopes, and offline PCM pull for the C++ Export muxer.

### Risk 5: Three Coexisting Preview Stacks, Protected Files & R8 Stripping
- **Hotspot:** `PreviewEngine.kt` (legacy V1), `PreviewRenderer.kt` (V2, listed in `PROTECTED.txt`), `NativePreviewController.kt` (Beta), `EditorScreen.kt:322-414`, `app/proguard-rules.pro`.
- **Why it causes regressions/leaks:**
  - `EditorScreen.kt` unconditionally constructs `AudioEngine`, `ClipAudioContributor`, `PreviewRenderer`, and `FrameDriver` even when `useNativePreviewEngine == true`, holding extra threads/buffers and risking audio-focus conflicts (`AudioEngine` registers `onAudioFocusLost` even while Oboe is playing).
  - `PreviewRenderer.kt`, `FrameDriver.kt`, and `core/**` are listed in `PROTECTED.txt` and guarded by `checkRules`; premature modification risks breaking fallback/unit tests (100+ JVM tests in `app/src/test/`).
  - `release` and `perf` builds enable R8 (`isMinifyEnabled = true`), so any new JNI classes, native methods, or C++→Kotlin callback methods omitted from `app/proguard-rules.pro` will fail only in release/perf APKs (`NoSuchMethodError` / `UnsatisfiedLinkError`).
