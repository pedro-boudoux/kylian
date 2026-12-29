cmake_minimum_required(VERSION 3.22.1)
project(kylian LANGUAGES C CXX)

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

# The library stores its matrices in a layout that multiplies quickly, except those that its table lists for a
# convolution. The table is wrong about two in every layer, which are only ever multiplied. The fast layout saves about
# a tenth of a pass. It adds up in another order, so the last digit can differ, but not how good the text is: there were
# 180 instead of 179 word errors in 8,868 words. The library's folder can be someone's own checkout, so this compiles a
# corrected copy instead of changing it.
get_target_property(PARAKEET_FROM parakeet SOURCE_DIR)
set(PARAKEET_COPY "${CMAKE_CURRENT_BINARY_DIR}/parakeet")
file(READ "${PARAKEET_FROM}/parakeet-arch.h" PARAKEET_TABLE)
set(PARAKEET_MISTAKE "(PARAKEET_TENSOR_ENC_CONV_PW[12]_WEIGHT, *)GGML_OP_IM2COL")
string(REGEX MATCHALL "${PARAKEET_MISTAKE}" PARAKEET_MISTAKES "${PARAKEET_TABLE}")
list(LENGTH PARAKEET_MISTAKES PARAKEET_MISTAKE_COUNT)
if(NOT PARAKEET_MISTAKE_COUNT EQUAL 2)
    message(FATAL_ERROR "parakeet-arch.h has changed. Remove this if it lists pointwise_conv1 and 2 for GGML_OP_MUL_MAT by now.")
endif()
string(REGEX REPLACE "${PARAKEET_MISTAKE}" "\\1GGML_OP_MUL_MAT" PARAKEET_TABLE "${PARAKEET_TABLE}")
file(CONFIGURE OUTPUT "${PARAKEET_COPY}/parakeet-arch.h" CONTENT "${PARAKEET_TABLE}" @ONLY)
configure_file("${PARAKEET_FROM}/parakeet.cpp" "${PARAKEET_COPY}/parakeet.cpp" COPYONLY)
set_target_properties(parakeet PROPERTIES SOURCES "${PARAKEET_COPY}/parakeet.cpp")

add_library(kylian_parakeet SHARED parakeet_jni.cpp parakeet_loader.cpp)

target_link_libraries(kylian_parakeet PRIVATE parakeet log)

if(NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(kylian_parakeet PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
    target_link_options(kylian_parakeet PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
endif()

# parakeet_jni.cpp hooks this to stop a pass in the middle of the encoder.
target_link_options(kylian_parakeet PRIVATE -Wl,--wrap=ggml_backend_sched_graph_compute)

# parakeet_loader.cpp hooks this to fill several tensors at the same time.
target_link_options(kylian_parakeet PRIVATE -Wl,--wrap=ggml_backend_tensor_set)

# The language model for AI Compose runs in the prebuilt C library of LiteRT-LM, unpacked by Gradle.
add_library(litert_lm SHARED IMPORTED)
set_target_properties(litert_lm PROPERTIES
    IMPORTED_LOCATION "${KYLIAN_LITERT_LM_DIR}/lib/${ANDROID_ABI}/liblitert-lm.so"
    INTERFACE_INCLUDE_DIRECTORIES "${KYLIAN_LITERT_LM_DIR}/include"
)
add_library(kylian_writer SHARED writer_jni.cpp)
target_link_libraries(kylian_writer PRIVATE litert_lm)
target_compile_options(kylian_writer PRIVATE -fvisibility=hidden)

# Android 15+ requires 16 KB ELF page alignment for native libraries.
target_link_options(kylian_parakeet PRIVATE -Wl,-z,max-page-size=16384)
target_link_options(kylian_writer PRIVATE -Wl,-z,max-page-size=16384)
