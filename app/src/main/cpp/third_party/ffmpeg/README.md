# FlowCut LGPL FFmpeg Prebuilt Integration (Android)

FlowCut's C++ media engine (`flowcut_native`) builds out of the box with `FLOWCUT_HAS_FFMPEG=0` using Android NDK `AMediaExtractor` / `AMediaCodec` (`mediandk`) + Google Oboe.

Dropping in prebuilt **LGPL-only** FFmpeg shared libraries automatically enables `FLOWCUT_HAS_FFMPEG=1` in `app/src/main/cpp/CMakeLists.txt` with zero Gradle edits.

## Expected Directory Layout

```text
app/src/main/cpp/third_party/ffmpeg/
├── arm64-v8a/
│   ├── include/
│   │   ├── libavcodec/
│   │   ├── libavformat/
│   │   ├── libavutil/
│   │   ├── libswresample/
│   │   └── libswscale/
│   └── lib/
│       ├── libavcodec.so
│       ├── libavformat.so
│       ├── libavutil.so
│       ├── libswresample.so
│       └── libswscale.so
└── armeabi-v7a/
    ├── include/
    └── lib/
```

Also place the `.so` files in `app/src/main/jniLibs/<abi>/` (handled automatically by `scripts/setup_ffmpeg_android.sh`) so Gradle packages them into the APK alongside `libflowcut_native.so`.

## LGPL-Only Configure Flags

To stay strictly LGPL v2.1+ compliant (no GPL or non-free components):

```bash
./configure \
  --disable-gpl \
  --disable-nonfree \
  --enable-shared \
  --disable-static \
  --disable-programs \
  --disable-doc \
  --disable-avdevice \
  --disable-postproc \
  --disable-network \
  --disable-everything \
  --enable-protocol=file \
  --enable-decoder=h264,hevc,vp9,mpeg4,aac,mp3,opus,pcm_s16le \
  --enable-demuxer=mov,matroska,mp3,wav \
  --enable-parser=h264,hevc,vp9,mpeg4video,aac,mpegaudio,opus \
  --enable-swscale \
  --enable-swresample
```

## Quick Build Helper

Run from the repository root with `ANDROID_NDK_HOME` pointing to your installed NDK (r26+):

```bash
ANDROID_NDK_HOME=/path/to/android-sdk/ndk/27.2.12479018 \
  bash scripts/setup_ffmpeg_android.sh
```
