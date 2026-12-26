cmake_minimum_required(VERSION 3.22.1)
project(kylian_parakeet LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Static single-library build: only the Parakeet speech engine + GGML CPU backend.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CPU ON CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    # Every Android 14+ arm64 device ships ARMv8.2+ with FP16 and dotprod;
    # Kotlin also checks /proc/cpuinfo before loading on unusual custom ROMs.
    set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod" CACHE STRING "" FORCE)
elseif(ANDROID_ABI STREQUAL "x86_64")
    # Keep emulator builds portable across host CPUs.
    set(GGML_AVX OFF CACHE BOOL "" FORCE)
    set(GGML_AVX2 OFF CACHE BOOL "" FORCE)
    set(GGML_FMA OFF CACHE BOOL "" FORCE)
    set(GGML_F16C OFF CACHE BOOL "" FORCE)
endif()

set(KYLIAN_WHISPER_CPP_DIR "" CACHE PATH "Optional local whisper.cpp checkout for offline builds")
if(NOT KYLIAN_WHISPER_CPP_DIR AND DEFINED ENV{KYLIAN_WHISPER_CPP_DIR})
    set(KYLIAN_WHISPER_CPP_DIR "$ENV{KYLIAN_WHISPER_CPP_DIR}")
endif()

if(KYLIAN_WHISPER_CPP_DIR AND EXISTS "${KYLIAN_WHISPER_CPP_DIR}/src/parakeet.cpp")
    message(STATUS "Using local whisper.cpp at ${KYLIAN_WHISPER_CPP_DIR}")
    add_subdirectory("${KYLIAN_WHISPER_CPP_DIR}" whisper_cpp_build EXCLUDE_FROM_ALL)
else()
    include(FetchContent)
    FetchContent_Declare(
        whisper_cpp
        URL https://github.com/ggml-org/whisper.cpp/archive/c331e9ca30b539cb5104150cabd654b6d6cd011c.tar.gz
        URL_HASH SHA256=eb9477674d4688b6ceb2681730b1ebb7967c14330e951a8dd30a925feaa11643
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    )
    FetchContent_MakeAvailable(whisper_cpp)
endif()

add_library(kylian_parakeet SHARED parakeet_jni.cpp)

target_link_libraries(kylian_parakeet PRIVATE parakeet log)

if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(kylian_parakeet PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
    target_link_options(kylian_parakeet PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
endif()

# parakeet_jni.cpp hooks this to stop a pass in the middle of the encoder.
target_link_options(kylian_parakeet PRIVATE -Wl,--wrap=ggml_backend_sched_graph_compute)

# Android 15+ requires 16 KB ELF page alignment for native libraries.
target_link_options(kylian_parakeet PRIVATE -Wl,-z,max-page-size=16384)
