#!/usr/bin/env bash
set -euo pipefail

# Builds minimal LGPL-only FFmpeg shared libraries for FlowCut (arm64-v8a & armeabi-v7a)
# and installs headers + .so libraries into app/src/main/cpp/third_party/ffmpeg/<abi>/
# and app/src/main/jniLibs/<abi>/.

FFMPEG_VERSION="${FFMPEG_VERSION:-7.1}"
API_LEVEL="${API_LEVEL:-30}"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
WORK_DIR="${ROOT_DIR}/.ffmpeg-build"
OUT_BASE="${ROOT_DIR}/app/src/main/cpp/third_party/ffmpeg"
JNILIBS_BASE="${ROOT_DIR}/app/src/main/jniLibs"

if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}/toolchains/llvm/prebuilt" ]]; then
  echo "ERROR: Set ANDROID_NDK_HOME to a valid Android NDK installation (e.g. \$ANDROID_SDK_ROOT/ndk/27.2.12479018)." >&2
  exit 1
fi

HOST_TAG="$(ls -1 "${NDK_DIR}/toolchains/llvm/prebuilt" | head -n 1)"
TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}"
SRC_DIR="${WORK_DIR}/ffmpeg-${FFMPEG_VERSION}"

mkdir -p "${WORK_DIR}"
if [[ ! -d "${SRC_DIR}" ]]; then
  echo "Downloading FFmpeg ${FFMPEG_VERSION}..."
  curl -fsSL "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz" -o "${WORK_DIR}/ffmpeg.tar.xz"
  tar -xf "${WORK_DIR}/ffmpeg.tar.xz" -C "${WORK_DIR}"
fi

build_abi() {
  local ABI="$1"
  local ARCH="$2"
  local CPU="$3"
  local TARGET_PREFIX="$4"
  local EXTRA_CFLAGS="$5"
  local PREFIX="${OUT_BASE}/${ABI}"

  echo "=== Building LGPL FFmpeg ${FFMPEG_VERSION} for ${ABI} (API ${API_LEVEL}) ==="
  mkdir -p "${PREFIX}" "${JNILIBS_BASE}/${ABI}"
  pushd "${SRC_DIR}" >/dev/null
  make distclean >/dev/null 2>&1 || true

  ./configure \
    --prefix="${PREFIX}" \
    --target-os=android \
    --arch="${ARCH}" \
    --cpu="${CPU}" \
    --enable-cross-compile \
    --sysroot="${TOOLCHAIN}/sysroot" \
    --cc="${TOOLCHAIN}/bin/${TARGET_PREFIX}${API_LEVEL}-clang" \
    --cxx="${TOOLCHAIN}/bin/${TARGET_PREFIX}${API_LEVEL}-clang++" \
    --ar="${TOOLCHAIN}/bin/llvm-ar" \
    --nm="${TOOLCHAIN}/bin/llvm-nm" \
    --ranlib="${TOOLCHAIN}/bin/llvm-ranlib" \
    --strip="${TOOLCHAIN}/bin/llvm-strip" \
    --extra-cflags="-O2 -fPIC ${EXTRA_CFLAGS}" \
    --extra-ldflags="-Wl,-z,max-page-size=16384" \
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

  make -j"$(nproc 2>/dev/null || echo 4)"
  make install
  for lib in avformat avcodec avutil swscale swresample; do
    cp -f "${PREFIX}/lib/lib${lib}.so" "${JNILIBS_BASE}/${ABI}/lib${lib}.so"
  done
  popd >/dev/null
}

build_abi "arm64-v8a" "aarch64" "armv8-a" "aarch64-linux-android" ""
build_abi "armeabi-v7a" "arm" "armv7-a" "armv7a-linux-androideabi" "-mfloat-abi=softfp -mfpu=neon"

echo "Done! LGPL FFmpeg libraries installed under ${OUT_BASE} and ${JNILIBS_BASE}."
