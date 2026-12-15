cmake_minimum_required(VERSION 3.22.1)
project(subnova_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Strip unused llama.cpp / ggml targets
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP          OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD         OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL            OFF CACHE BOOL "" FORCE)

set(GGML_BUILD_TESTS         OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES      OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE           OFF CACHE BOOL "" FORCE)
set(GGML_BLAS                OFF CACHE BOOL "" FORCE)
set(GGML_RPC                 OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS    OFF CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK          ON  CACHE BOOL "" FORCE)
set(GGML_LTO                 ON  CACHE BOOL "" FORCE)
set(GGML_SCHED_MAX_COPIES    1   CACHE STRING "" FORCE)

# Default: pure SM8850 KleidiAI NEON+i8mm CPU backend (overridable via -PsubnovaArmArch / -PsubnovaKleidiAi)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    if(NOT DEFINED GGML_CPU_KLEIDIAI)
        set(GGML_CPU_KLEIDIAI ON CACHE BOOL "Enable ARM KleidiAI micro-kernels")
    endif()
    if(NOT DEFINED GGML_CPU_ARM_ARCH)
        set(GGML_CPU_ARM_ARCH "armv8.6-a+dotprod+fp16+fp16fml+i8mm+bf16+rcpc" CACHE STRING "Target ARM64 architecture flags")
    endif()
else()
    set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
endif()

set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
add_compile_definitions(SUBNOVA_HAS_VULKAN=0)

# Safe IEEE-754 compliant fast codegen for BOTH C and C++ (never -ffast-math / -ffinite-math-only)
add_compile_options(
    $<$<AND:$<COMPILE_LANGUAGE:C,CXX>,$<CONFIG:Release>>:-O3>
    $<$<AND:$<COMPILE_LANGUAGE:C,CXX>,$<CONFIG:Release>>:-DNDEBUG>
    $<$<COMPILE_LANGUAGE:C,CXX>:-fno-math-errno>
    $<$<COMPILE_LANGUAGE:C,CXX>:-fno-trapping-math>
    $<$<COMPILE_LANGUAGE:C,CXX>:-fvisibility=hidden>
    $<$<COMPILE_LANGUAGE:CXX>:-fvisibility-inlines-hidden>
    $<$<COMPILE_LANGUAGE:C,CXX>:-ffunction-sections>
    $<$<COMPILE_LANGUAGE:C,CXX>:-fdata-sections>
)

if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    message(FATAL_ERROR
        "Missing llama.cpp source tree at '${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp'. "
        "Clone https://github.com/ggml-org/llama.cpp into app/src/main/cpp/llama.cpp "
        "or run build_all_in_one.ps1 first.")
endif()

add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp" llama.cpp-build EXCLUDE_FROM_ALL)

add_library(subnova_llama SHARED llama_jni.cpp)

target_link_libraries(subnova_llama
    PRIVATE
        llama
        android
        log
)

include(CheckIPOSupported)
check_ipo_supported(RESULT SUBNOVA_IPO_OK OUTPUT SUBNOVA_IPO_ERR)
if(SUBNOVA_IPO_OK)
    set_property(TARGET subnova_llama PROPERTY INTERPROCEDURAL_OPTIMIZATION_RELEASE TRUE)
endif()

target_link_options(subnova_llama PRIVATE
    -Wl,--gc-sections
    -Wl,--icf=safe
    -Wl,-O2
)
