cmake_minimum_required(VERSION 3.22)
project(agent_worker LANGUAGES C CXX)

# Baseline dichiarate e verificate:
#   - Target:    Samsung Galaxy A51 (SM-A515F, Exynos 9611, ARMv8.0-A puro — NO dotprod/i8mm/fp16)
#   - OS:        LineageOS 23.2 / Android 16 (API 36), ANDROID_PLATFORM=android-28
#   - NDK:       28.2.13676358 (r28 LTS, Clang 19)
#   - CMake:     4.1.2 + Ninja
#   - llama.cpp: commit d2f83055d (ggml 0.19.0, include lfm2, qwen35, Android CPU affinity fix #26838)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

set(LLAMA_CPP_DIR "C:/AI/llama-openvino-build/llama.cpp" CACHE PATH "Path to ggml-org/llama.cpp checkout (commit d2f83055d)")
if(NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "LLAMA_CPP_DIR non valido: ${LLAMA_CPP_DIR}")
endif()

# Guardrail obbligatori anti-SIGILL per Exynos 9611 (ARMv8.0-A + NEON puro)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_RPC OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)

add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_BINARY_DIR}/llama_sub" EXCLUDE_FROM_ALL)

# Eseguibile PIE impacchettato come libagent_worker.so in jniLibs/arm64-v8a/
# (eseguibile da nativeLibraryDir sotto policy W^X noexec di Android 10-16)
add_executable(agent_worker
    src/main.cpp
    src/llama_engine.cpp
    src/uds_server.cpp
)

set_target_properties(agent_worker PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "agent_worker"
    SUFFIX ".so"
)

target_include_directories(agent_worker PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
    "${LLAMA_CPP_DIR}/include"
    "${LLAMA_CPP_DIR}/ggml/include"
    "${LLAMA_CPP_DIR}/vendor"
)

target_compile_options(agent_worker PRIVATE
    -O3
    -march=armv8-a
    -mtune=cortex-a73
    -fvisibility=hidden
    -Wall
    -Wextra
)

target_link_options(agent_worker PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--gc-sections
)

target_link_libraries(agent_worker PRIVATE
    llama
    log
)

# Micro-client standalone solo per test ADB UDS in /data/local/tmp (non incluso nell'APK)
add_executable(uds_probe
    src/uds_probe.cpp
)

target_compile_options(uds_probe PRIVATE
    -O2
    -march=armv8-a
    -Wall
)

target_link_options(uds_probe PRIVATE
    -Wl,-z,max-page-size=16384
)
