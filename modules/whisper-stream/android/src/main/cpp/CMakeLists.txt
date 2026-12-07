cmake_minimum_required(VERSION 3.22)
project(whisper_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON) # static libs get linked into a shared .so

# whisper.cpp v1.9.6 is vendored in the repo, so builds are reproducible and need no network.
set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/whisper.cpp)

# Build whisper + ggml as static libs and link them into ONE small .so.
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS     OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)  # ggml's own thread pool; no libomp to ship
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)

if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
  # fp16 + dot-product kernels: ~2x faster quantized matmul on Cortex-A55/A75/A76 and newer
  # (Snapdragon 7xx/6xx, Helio G8x/G9x, Exynos 9xx and up).
  set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod" CACHE STRING "" FORCE)
endif()

add_subdirectory(${WHISPER_DIR} whisper-build EXCLUDE_FROM_ALL)

add_library(whisper_jni SHARED whisper_jni.cpp)
target_link_libraries(whisper_jni PRIVATE whisper)

if(ANDROID)
  find_library(LOG_LIB log)
  target_link_libraries(whisper_jni PRIVATE ${LOG_LIB} android)
  # Required for Android 15+ devices with 16 KB memory pages.
  target_link_options(whisper_jni PRIVATE "-Wl,-z,max-page-size=16384")
else()
  # Host (desktop) build, used only to test the JNI code on a PC.
  find_package(JNI REQUIRED)
  target_include_directories(whisper_jni PRIVATE ${JNI_INCLUDE_DIRS})
endif()

if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
  target_compile_options(whisper_jni PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
  target_link_options(whisper_jni PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
endif()
