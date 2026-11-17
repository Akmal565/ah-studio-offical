cmake_minimum_required(VERSION 3.22.1)

project("ah_engine" C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    ah_engine
    SHARED
    ah_engine.cpp
    render/GpuRenderEngine.cpp
    render/NextGenGpuCompositionEngine.cpp
    native_bridge.cpp
    retouch_jni.cpp
)

find_library(gles-lib GLESv3)
find_library(egl-lib EGL)
find_library(android-lib android)
find_library(log-lib log)

target_link_libraries(
    ah_engine
    ${gles-lib}
    ${egl-lib}
    ${android-lib}
    ${log-lib}
)

# Android 15+/targetSdk 35+ devices may use 16 KB memory pages.
target_link_options(ah_engine PRIVATE "-Wl,-z,max-page-size=16384")

# ─────────────────────────────────────────────────────────────────────────────
# Offline Auto Captions Engine (whisper.cpp v1.6.2 + JNI bridge)
# Built as a dedicated shared library (`libah_whisper.so`) so `libah_engine.so`
# startup cost and symbol table remain untouched until Auto Captions is used.
# ─────────────────────────────────────────────────────────────────────────────
add_library(
    ah_whisper
    SHARED
    whisper/ggml.c
    whisper/ggml-alloc.c
    whisper/ggml-backend.c
    whisper/ggml-quants.c
    whisper/whisper.cpp
    whisper_jni.cpp
)

target_include_directories(
    ah_whisper
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/whisper
)

target_compile_definitions(
    ah_whisper
    PRIVATE
    NDEBUG
    _GNU_SOURCE
    GGML_VERSION="1.6.2"
    GGML_COMMIT="v1.6.2"
    WHISPER_VERSION="1.6.2"
)

# Force -O3 even in Debug builds so quantized matrix multiplications run at full native speed.
target_compile_options(
    ah_whisper
    PRIVATE
    -O3
    -funroll-loops
    -fPIC
    -pthread
)

if (ANDROID_ABI STREQUAL "armeabi-v7a")
    target_compile_options(ah_whisper PRIVATE -mfpu=neon-vfpv4)
elseif (ANDROID_ABI STREQUAL "x86_64")
    # Android NDK x86_64 ABI guarantees SSE4.2 + POPCNT.
    target_compile_options(ah_whisper PRIVATE -msse4.2 -mpopcnt)
elseif (NOT ANDROID)
    target_compile_options(ah_whisper PRIVATE -march=native)
endif()

if (ANDROID)
    target_link_options(ah_whisper PRIVATE "-Wl,-z,max-page-size=16384")
    target_link_libraries(
        ah_whisper
        ${android-lib}
        ${log-lib}
        m
    )
else()
    target_link_libraries(
        ah_whisper
        pthread
        m
    )
endif()
