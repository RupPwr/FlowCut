#!/usr/bin/env bash
set -euo pipefail

# Builds minimal, strictly LGPL-2.1 FFmpeg shared libraries for FlowCut
# (arm64-v8a & armeabi-v7a, Android API 30, 16KB page-size aligned, unversioned SONAMEs).
#
# Output layout:
#   Headers : app/src/main/cpp/third_party/ffmpeg/include/
#   ABI libs: app/src/main/cpp/third_party/ffmpeg/lib/<abi>/lib{avutil,swresample,swscale,avcodec,avformat}.so
#   APK libs: app/src/main/jniLibs/<abi>/lib{avutil,swresample,swscale,avcodec,avformat}.so

FFMPEG_VERSION="${FFMPEG_VERSION:-7.1}"
API_LEVEL="${API_LEVEL:-30}"
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
WORK_DIR="${ROOT_DIR}/.ffmpeg-build"
OUT_BASE="${ROOT_DIR}/app/src/main/cpp/third_party/ffmpeg"
JNILIBS_BASE="${ROOT_DIR}/app/src/main/jniLibs"

# Resolve Android NDK directory (explicit env var or latest under ANDROID_SDK_ROOT/ANDROID_HOME)
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK_DIR}" ]]; then
  SDK_DIR="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  if [[ -n "${SDK_DIR}" && -d "${SDK_DIR}/ndk" ]]; then
    LATEST_NDK="$(ls -1 "${SDK_DIR}/ndk" | sort -V | tail -n 1 || true)"
    if [[ -n "${LATEST_NDK}" ]]; then
      NDK_DIR="${SDK_DIR}/ndk/${LATEST_NDK}"
    fi
  fi
fi

if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}/toolchains/llvm/prebuilt" ]]; then
  echo "ERROR: Set ANDROID_NDK_HOME (or ANDROID_SDK_ROOT with an installed NDK) to a valid Android NDK." >&2
  exit 1
fi

HOST_TAG="$(ls -1 "${NDK_DIR}/toolchains/llvm/prebuilt" | head -n 1)"
TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}"
READELF="${TOOLCHAIN}/bin/llvm-readelf"

# Resolve GNU make (system make or NDK prebuilt make)
if command -v make >/dev/null 2>&1; then
  MAKE_BIN="$(command -v make)"
elif [[ -x "${NDK_DIR}/prebuilt/${HOST_TAG}/bin/make" ]]; then
  MAKE_BIN="${NDK_DIR}/prebuilt/${HOST_TAG}/bin/make"
else
  echo "ERROR: GNU make not found in PATH or NDK prebuilts." >&2
  exit 1
fi

SRC_DIR="${WORK_DIR}/ffmpeg-${FFMPEG_VERSION}"
mkdir -p "${WORK_DIR}"

if [[ ! -d "${SRC_DIR}" ]]; then
  if command -v xz >/dev/null 2>&1; then
    ARCHIVE="${WORK_DIR}/ffmpeg-${FFMPEG_VERSION}.tar.xz"
    URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz"
    echo "Downloading ${URL}..."
    curl -fsSL "${URL}" -o "${ARCHIVE}"
    tar -xf "${ARCHIVE}" -C "${WORK_DIR}"
  else
    ARCHIVE="${WORK_DIR}/ffmpeg-${FFMPEG_VERSION}.tar.gz"
    URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.gz"
    echo "Downloading ${URL}..."
    curl -fsSL "${URL}" -o "${ARCHIVE}"
    tar -xzf "${ARCHIVE}" -C "${WORK_DIR}"
  fi
fi

# Patch FFmpeg's configure for unversioned Android SONAMEs (lib<name>.so, NO .so.61 suffixes)
# so Android dlopen resolves cross-library DT_NEEDED entries cleanly.
patch_configure_unversioned_sonames() {
  local cfg="${SRC_DIR}/configure"
  if grep -q "FLOWCUT_UNVERSIONED_SONAME_PATCHED" "${cfg}"; then
    return 0
  fi
  echo "Patching FFmpeg configure for unversioned SONAMEs..."
  cp "${cfg}" "${cfg}.orig"
  python3 - "${cfg}" <<'PYEOF'
import sys

path = sys.argv[1]
with open(path, "r", encoding="utf-8") as f:
    content = f.read()

replacements = [
    (
        "SLIBNAME_WITH_MAJOR='$(SLIBNAME).$(LIBMAJOR)'",
        "SLIBNAME_WITH_MAJOR='$(SLIBNAME)' # FLOWCUT_UNVERSIONED_SONAME_PATCHED",
    ),
    (
        "SLIB_INSTALL_NAME='$(SLIBNAME_WITH_VERSION)'",
        "SLIB_INSTALL_NAME='$(SLIBNAME)'",
    ),
    (
        "SLIB_INSTALL_LINKS='$(SLIBNAME_WITH_MAJOR) $(SLIBNAME)'",
        "SLIB_INSTALL_LINKS=''",
    ),
    (
        "LIB_INSTALL_EXTRA_CMD='$$(RANLIB) \"$(LIBDIR)/$(LIBNAME)\"'",
        "LIB_INSTALL_EXTRA_CMD='$$(RANLIB) \"$(LIBDIR)/$(LIBNAME)\"'",
    ),
]

for old, new in replacements:
    if old not in content:
        raise SystemExit(f"ERROR: Expected pattern not found in configure: {old}")
    content = content.replace(old, new)

# Ensure SLIBNAME_WITH_VERSION also resolves unversioned
content = content.replace(
    "SLIBNAME_WITH_VERSION='$(SLIBNAME).$(LIBVERSION)'",
    "SLIBNAME_WITH_VERSION='$(SLIBNAME)'",
)

with open(path, "w", encoding="utf-8") as f:
    f.write(content)
PYEOF
  chmod +x "${cfg}"
}

patch_configure_unversioned_sonames

LIBS_TO_PACKAGE=(avutil swresample swscale avcodec avformat)

verify_abi_libs() {
  local ABI="$1"
  local LIB_DIR="${OUT_BASE}/lib/${ABI}"
  echo "=== Verifying ${ABI} SONAMEs, DT_NEEDED, and 16KB PT_LOAD alignment ==="
  for lib in "${LIBS_TO_PACKAGE[@]}"; do
    local so_path="${LIB_DIR}/lib${lib}.so"
    if [[ ! -f "${so_path}" ]]; then
      echo "ERROR: Missing expected shared library ${so_path}" >&2
      exit 1
    fi

    local soname
    soname="$("${READELF}" -d "${so_path}" | awk '/\(SONAME\)/ { gsub(/[\[\]]/, "", $NF); print $NF }')"
    if [[ "${soname}" != "lib${lib}.so" ]]; then
      echo "ERROR: ${so_path} has unexpected DT_SONAME='${soname}' (expected 'lib${lib}.so')" >&2
      exit 1
    fi

    local bad_needed
    bad_needed="$("${READELF}" -d "${so_path}" | awk '/\(NEEDED\)/ { gsub(/[\[\]]/, "", $NF); print $NF }' | grep -E '\.so\.[0-9]+' || true)"
    if [[ -n "${bad_needed}" ]]; then
      echo "ERROR: ${so_path} has versioned DT_NEEDED entries: ${bad_needed}" >&2
      exit 1
    fi

    local bad_align
    bad_align="$("${READELF}" -l "${so_path}" | awk '$1 == "LOAD" { if ($NF != "0x4000") print $0 }' || true)"
    if [[ -n "${bad_align}" ]]; then
      echo "ERROR: ${so_path} has PT_LOAD segment not 16KB-aligned (expected 0x4000):" >&2
      echo "${bad_align}" >&2
      exit 1
    fi

    local size_bytes
    size_bytes="$(wc -c < "${so_path}" | tr -d ' ')"
    echo "  OK  ${ABI}/lib${lib}.so  size=${size_bytes}B  SONAME=${soname}  PT_LOAD=0x4000"
  done
}

build_abi() {
  local ABI="$1"
  local ARCH="$2"
  local CPU="$3"
  local TARGET_PREFIX="$4"
  local EXTRA_CFLAGS="$5"
  local STAGE_PREFIX="${WORK_DIR}/stage-${ABI}"

  echo "=== Building LGPL-2.1 FFmpeg ${FFMPEG_VERSION} for ${ABI} (API ${API_LEVEL}) ==="
  rm -rf "${STAGE_PREFIX}"
  mkdir -p "${STAGE_PREFIX}" "${OUT_BASE}/include" "${OUT_BASE}/lib/${ABI}" "${JNILIBS_BASE}/${ABI}"

  pushd "${SRC_DIR}" >/dev/null
  "${MAKE_BIN}" distclean >/dev/null 2>&1 || true

  # If no host C compiler is installed (e.g. minimal NDK container), satisfy configure's
  # C11 host_cc compile-only probe using the NDK clang + sysroot (no host binaries are built
  # because --disable-hardcoded-tables --disable-programs --disable-doc are enabled).
  local HOST_CC_ARGS=()
  if ! command -v gcc >/dev/null 2>&1 && ! command -v clang >/dev/null 2>&1; then
    HOST_CC_ARGS+=(
      --host-cc="${TOOLCHAIN}/bin/${TARGET_PREFIX}${API_LEVEL}-clang"
      --host-cflags="--sysroot=${TOOLCHAIN}/sysroot"
    )
  fi

  # Note:
  # - Strictly LGPL 2.1 (--disable-gpl --disable-nonfree --disable-version3).
  # - swscale is explicitly enabled because NativeVideoTrackDecoder.cpp uses libswscale for SW fallback.
  # - In FFmpeg, the 'mov' demuxer handles MP4, MOV, M4A, and 3GP containers (mp4 is a muxer name).
  ./configure \
    --prefix="${STAGE_PREFIX}" \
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
    "${HOST_CC_ARGS[@]}" \
    --extra-cflags="-O2 -fPIC ${EXTRA_CFLAGS}" \
    --extra-ldflags="-Wl,-z,max-page-size=16384" \
    --disable-gpl \
    --disable-nonfree \
    --disable-version3 \
    --enable-shared \
    --disable-static \
    --disable-debug \
    --disable-symver \
    --disable-vulkan \
    --disable-hardcoded-tables \
    --disable-programs \
    --disable-doc \
    --disable-avdevice \
    --disable-avfilter \
    --disable-postproc \
    --disable-network \
    --disable-everything \
    --enable-swresample \
    --enable-swscale \
    --enable-zlib \
    --enable-protocol=file,pipe \
    --enable-demuxer=mov,matroska,mpegts,mp3,aac,wav,ogg,flac,image2 \
    --enable-muxer=mp4,mov,adts,wav \
    --enable-parser=h264,hevc,mpeg4video,aac,aac_latm,mpegaudio,opus,vorbis,vp8,vp9 \
    --enable-decoder=h264,hevc,mpeg4,vp8,vp9,aac,aac_latm,mp3,mp3float,opus,vorbis,flac,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_u8,mjpeg,png \
    --enable-encoder=aac,pcm_s16le \
    --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,extract_extradata

  "${MAKE_BIN}" -j"$(nproc 2>/dev/null || echo 4)"
  "${MAKE_BIN}" install
  popd >/dev/null

  # Install shared headers (verified identical across arm64-v8a and armeabi-v7a)
  rm -rf "${OUT_BASE}/include"
  cp -R "${STAGE_PREFIX}/include" "${OUT_BASE}/include"

  # Install stripped unversioned .so libraries to both third_party/ffmpeg/lib/<abi>/ and jniLibs/<abi>/
  for lib in "${LIBS_TO_PACKAGE[@]}"; do
    cp -f "${STAGE_PREFIX}/lib/lib${lib}.so" "${OUT_BASE}/lib/${ABI}/lib${lib}.so"
    cp -f "${STAGE_PREFIX}/lib/lib${lib}.so" "${JNILIBS_BASE}/${ABI}/lib${lib}.so"
  done

  verify_abi_libs "${ABI}"
}

build_abi "arm64-v8a" "aarch64" "armv8-a" "aarch64-linux-android" ""
build_abi "armeabi-v7a" "arm" "armv7-a" "armv7a-linux-androideabi" "-mfloat-abi=softfp -mfpu=neon"

# Confirm headers generated for arm64-v8a and armeabi-v7a match cleanly
if ! diff -rq "${WORK_DIR}/stage-arm64-v8a/include" "${WORK_DIR}/stage-armeabi-v7a/include" >/dev/null; then
  echo "WARNING: FFmpeg headers differ slightly between arm64-v8a and armeabi-v7a; inspect diff:" >&2
  diff -ru "${WORK_DIR}/stage-arm64-v8a/include" "${WORK_DIR}/stage-armeabi-v7a/include" || true
fi

echo "Done! Strictly LGPL-2.1 16KB-aligned FFmpeg libraries installed under:"
echo "  Headers : ${OUT_BASE}/include"
echo "  ABI libs: ${OUT_BASE}/lib/<abi>"
echo "  jniLibs : ${JNILIBS_BASE}/<abi>"
