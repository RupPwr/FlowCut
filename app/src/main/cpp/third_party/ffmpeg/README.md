# FlowCut LGPL FFmpeg Prebuilt Integration (Android)

FlowCut's C++20 media engine (`flowcut_native`) requires prebuilt **strictly LGPL v2.1** FFmpeg shared libraries (`libavformat`, `libavcodec`, `libswresample`, `libavutil`, and `libswscale` for the software video decoder fallback) with:
- **16KB page-size alignment** (`-Wl,-z,max-page-size=16384`) for Android 15/16+ devices
- **Unversioned SONAMEs & DT_NEEDED** (`libavutil.so`, `libavcodec.so`, `libavformat.so`, `libswresample.so`, `libswscale.so` — no `.so.61` suffixes) for clean Android `dlopen` resolution

## Expected Directory Layout

```text
app/src/main/cpp/third_party/ffmpeg/
├── include/
│   ├── libavcodec/
│   ├── libavformat/
│   ├── libavutil/
│   ├── libswresample/
│   └── libswscale/
└── lib/
    ├── arm64-v8a/
    │   ├── libavcodec.so
    │   ├── libavformat.so
    │   ├── libavutil.so
    │   ├── libswresample.so
    │   └── libswscale.so
    └── armeabi-v7a/
        ├── libavcodec.so
        ├── libavformat.so
        ├── libavutil.so
        ├── libswresample.so
        └── libswscale.so
```

The same ABI `.so` files are placed in `app/src/main/jniLibs/<abi>/` (handled automatically by `scripts/setup_ffmpeg_android.sh`) so Gradle packages them uncompressed (`useLegacyPackaging = false`) alongside `libflowcut_native.so`.

## Build & Verify

Run from the repository root with `ANDROID_NDK_HOME` (or `ANDROID_SDK_ROOT` containing an installed NDK r26+):

```bash
bash scripts/setup_ffmpeg_android.sh
```

The script downloads FFmpeg 7.1, patches `configure` for unversioned SONAMEs, builds `arm64-v8a` and `armeabi-v7a` targeting Android API 30, installs headers and `.so` libraries, and verifies `DT_SONAME`, `DT_NEEDED`, and `0x4000` `PT_LOAD` alignment using `llvm-readelf`.
