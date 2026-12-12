cmake_minimum_required(VERSION 3.22.1)
project(flowcut_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Google Oboe audio engine imported via Android Gradle Prefab
find_package(oboe REQUIRED CONFIG)

# Android NDK system libraries
find_library(MEDIANDK_LIB mediandk REQUIRED)
find_library(ANDROID_LIB android REQUIRED)
find_library(EGL_LIB EGL REQUIRED)
find_library(GLESV3_LIB GLESv3 REQUIRED)
find_library(JNIGRAPHICS_LIB jnigraphics REQUIRED)
find_library(LOG_LIB log REQUIRED)

# Mandatory prebuilt LGPL FFmpeg integration (no silent fallback)
set(FFMPEG_ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ffmpeg")
set(FFMPEG_INCLUDE_DIR "${FFMPEG_ROOT_DIR}/include")
set(FFMPEG_LIB_DIR "${FFMPEG_ROOT_DIR}/lib/${ANDROID_ABI}")
# swscale is required by NativeVideoTrackDecoder.cpp SW fallback
set(FFMPEG_COMPONENTS avformat avcodec swresample avutil swscale)

if(NOT EXISTS "${FFMPEG_INCLUDE_DIR}/libavformat/avformat.h" OR
   NOT EXISTS "${FFMPEG_INCLUDE_DIR}/libavcodec/avcodec.h" OR
   NOT EXISTS "${FFMPEG_INCLUDE_DIR}/libswresample/swresample.h" OR
   NOT EXISTS "${FFMPEG_INCLUDE_DIR}/libavutil/avutil.h" OR
   NOT EXISTS "${FFMPEG_INCLUDE_DIR}/libswscale/swscale.h")
    message(FATAL_ERROR "FFmpeg prebuilts missing for ${ANDROID_ABI}. Run scripts/setup_ffmpeg_android.sh first.")
endif()

set(FFMPEG_TARGETS "")
foreach(comp ${FFMPEG_COMPONENTS})
    set(FFMPEG_SO "${FFMPEG_LIB_DIR}/lib${comp}.so")
    if(NOT EXISTS "${FFMPEG_SO}")
        message(FATAL_ERROR "FFmpeg prebuilts missing for ${ANDROID_ABI}. Run scripts/setup_ffmpeg_android.sh first.")
    endif()
    add_library(ffmpeg_${comp} SHARED IMPORTED)
    set_target_properties(ffmpeg_${comp} PROPERTIES
        IMPORTED_LOCATION "${FFMPEG_SO}"
    )
    list(APPEND FFMPEG_TARGETS ffmpeg_${comp})
endforeach()

message(STATUS "[FlowCut Native] Mandatory LGPL FFmpeg validated for ${ANDROID_ABI} (C++20, FLOWCUT_HAS_FFMPEG=1)")

add_library(flowcut_native SHARED
    core/NativeEngine.cpp
    core/NativeFoundationDiagnostics.cpp
    core/NativeHandleRegistry.cpp
    core/NativeKeyframeEvaluator.cpp
    core/NativePerformanceGovernor.cpp
    core/NativeTimeMap.cpp
    core/NativeTimelineSnapshot.cpp
    core/NativeTimelineGraph.cpp
    codec/NativeDeviceQuirkRegistry.cpp
    audio/NativeMasterClock.cpp
    audio/NativeAudioDsp.cpp
    audio/NativeAudioTrackDecoder.cpp
    audio/NativeAudioMixerPipeline.cpp
    audio/NativeOboeMixer.cpp
    audio/NativeWaveformExtractor.cpp
    video/NativeVideoTrackDecoder.cpp
    video/NativeDecoderPool.cpp
    gl/NativeEglContext.cpp
    gl/NativeFboPool.cpp
    gl/NativeShaderProgramCache.cpp
    gl/NativeImageTextureCache.cpp
    gl/NativeOverlayTextureCache.cpp
    gl/NativeRenderThread.cpp
    gl/NativeGlCompositor.cpp
    gl/NativeSurfaceSlotManager.cpp
    media/NativeFfmpegDemuxer.cpp
    media/NativeMetadataProbe.cpp
    media/NativeThumbnailExtractor.cpp
    media/NativeFfmpegRemuxer.cpp
    media/NativeVideoReverser.cpp
    export/NativeFfmpegMp4Muxer.cpp
    export/NativeOfflineAudioEncoder.cpp
    export/NativeHardwareVideoEncoder.cpp
    export/NativeOfflineVideoDecoder.cpp
    export/NativeExportSession.cpp
    jni/FlowCutJniBridge.cpp
)

target_include_directories(flowcut_native PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${FFMPEG_INCLUDE_DIR}"
)

target_compile_definitions(flowcut_native PRIVATE
    FLOWCUT_HAS_FFMPEG=1
    FLOWCUT_ABI_NAME="${ANDROID_ABI}"
)

target_compile_options(flowcut_native PRIVATE
    -Wall
    -Wextra
    -Wno-unused-parameter
)

# 16 KB page alignment support for Android 15/16+ devices
target_link_options(flowcut_native PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(flowcut_native PRIVATE
    ${MEDIANDK_LIB}
    ${ANDROID_LIB}
    ${EGL_LIB}
    ${GLESV3_LIB}
    ${JNIGRAPHICS_LIB}
    ${LOG_LIB}
    oboe::oboe
    ${FFMPEG_TARGETS}
)
