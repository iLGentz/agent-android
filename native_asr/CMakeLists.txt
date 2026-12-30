cmake_minimum_required(VERSION 3.22)
project(agent_asr LANGUAGES C CXX)

# Baseline dichiarate e verificate:
#   - Target:      Samsung Galaxy A51 (SM-A515F, Exynos 9611, ARMv8.0-A puro — NO dotprod/i8mm/fp16)
#   - OS:          LineageOS 23.2 / Android 16 (API 36), ANDROID_PLATFORM=android-28
#   - NDK:         28.2.13676358 (r28 LTS, Clang 19)
#   - CMake:       4.1.2 + Ninja
#   - whisper.cpp: tag v1.9.6 (commit 96ec4d9823e9d0211944172da35f9f29134af990)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

set(WHISPER_CPP_DIR "C:/AI/whisper.cpp" CACHE PATH "Path to ggml-org/whisper.cpp checkout (v1.9.6)")
if(NOT EXISTS "${WHISPER_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "WHISPER_CPP_DIR non valido: ${WHISPER_CPP_DIR}")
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
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2 OFF CACHE BOOL "" FORCE)

add_subdirectory("${WHISPER_CPP_DIR}" "${CMAKE_BINARY_DIR}/whisper_sub" EXCLUDE_FROM_ALL)

# Eseguibile PIE on-demand impacchettato come libagent_asr.so in jniLibs/arm64-v8a/
# (eseguibile da nativeLibraryDir sotto policy W^X Android 10-16; zero RAM residua a fine trascrizione)
add_executable(agent_asr
    src/main.cpp
)

set_target_properties(agent_asr PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "agent_asr"
    SUFFIX ".so"
)

target_include_directories(agent_asr PRIVATE
    "${WHISPER_CPP_DIR}/include"
    "${WHISPER_CPP_DIR}/ggml/include"
)

target_compile_options(agent_asr PRIVATE
    -O3
    -march=armv8-a
    -mtune=cortex-a73
    -fvisibility=hidden
    -Wall
    -Wextra
)

target_link_options(agent_asr PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--gc-sections
)

target_link_libraries(agent_asr PRIVATE
    whisper
    log
)
