cmake_minimum_required(VERSION 3.22.1)
project(flowcut_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Google Oboe audio engine imported via Android Gradle Prefab
find_package(oboe REQUIRED CONFIG)

# Android NDK system libraries
find_library(MEDIANDK_LIB mediandk REQUIRED)
find_library(ANDROID_LIB android REQUIRED)
find_library(EGL_LIB EGL REQUIRED)
find_library(GLESV3_LIB GLESv3 REQUIRED)
find_library(LOG_LIB log REQUIRED)

# Conditional prebuilt LGPL FFmpeg integration
set(FFMPEG_ABI_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/ffmpeg/${ANDROID_ABI}")
set(FFMPEG_INCLUDE_DIR "${FFMPEG_ABI_DIR}/include")
set(FFMPEG_LIB_DIR "${FFMPEG_ABI_DIR}/lib")
set(FFMPEG_COMPONENTS avformat avcodec avutil swscale swresample)

set(FLOWCUT_HAS_FFMPEG 0)
set(FFMPEG_TARGETS "")
if(EXISTS "${FFMPEG_INCLUDE_DIR}/libavformat/avformat.h")
    set(ALL_FFMPEG_LIBS_FOUND TRUE)
    foreach(comp ${FFMPEG_COMPONENTS})
        if(NOT EXISTS "${FFMPEG_LIB_DIR}/lib${comp}.so")
            set(ALL_FFMPEG_LIBS_FOUND FALSE)
        endif()
    endforeach()

    if(ALL_FFMPEG_LIBS_FOUND)
        set(FLOWCUT_HAS_FFMPEG 1)
        foreach(comp ${FFMPEG_COMPONENTS})
            add_library(ffmpeg_${comp} SHARED IMPORTED)
            set_target_properties(ffmpeg_${comp} PROPERTIES
                IMPORTED_LOCATION "${FFMPEG_LIB_DIR}/lib${comp}.so"
            )
            list(APPEND FFMPEG_TARGETS ffmpeg_${comp})
        endforeach()
        message(STATUS "[FlowCut Native] Prebuilt LGPL FFmpeg found for ${ANDROID_ABI}; building with FLOWCUT_HAS_FFMPEG=1")
    else()
        message(STATUS "[FlowCut Native] FFmpeg headers found but one or more .so libs missing in ${FFMPEG_LIB_DIR}; building with FLOWCUT_HAS_FFMPEG=0")
    endif()
else()
    message(STATUS "[FlowCut Native] Prebuilt LGPL FFmpeg not installed for ${ANDROID_ABI} (FLOWCUT_HAS_FFMPEG=0). See app/src/main/cpp/third_party/ffmpeg/README.md or run scripts/setup_ffmpeg_android.sh.")
endif()

add_library(flowcut_native SHARED
    core/NativeEngine.cpp
    audio/NativeMasterClock.cpp
    audio/NativeAudioTrackDecoder.cpp
    audio/NativeOboeMixer.cpp
    video/NativeVideoTrackDecoder.cpp
    video/NativeDecoderPool.cpp
    gl/NativeGlCompositor.cpp
    gl/NativeSurfaceSlotManager.cpp
    media/NativeMetadataProbe.cpp
    jni/FlowCutJniBridge.cpp
)

target_include_directories(flowcut_native PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

if(FLOWCUT_HAS_FFMPEG EQUAL 1)
    target_include_directories(flowcut_native PRIVATE "${FFMPEG_INCLUDE_DIR}")
endif()

target_compile_definitions(flowcut_native PRIVATE
    FLOWCUT_HAS_FFMPEG=${FLOWCUT_HAS_FFMPEG}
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
    ${LOG_LIB}
    oboe::oboe
    ${FFMPEG_TARGETS}
)
