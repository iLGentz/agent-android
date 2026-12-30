# Cross-compila llama-completion e llama-bench da Windows 11 per Samsung Galaxy A51 (Exynos 9611)
# Target: arm64-v8a / ARMv8.0-A + NEON (NO dotprod, NO i8mm, NO fp16, NO KleidiAI, NO OpenMP)
# Baseline verificata:
#   - Android NDK: 28.2.13676358 (r28 LTS), API 28+ (esegue su Android 16 / API 36)
#   - CMake: 4.1.2 (Android SDK) + Ninja
#   - llama.cpp: commit d2f83055d (include PR #14620 lfm2, #17824 llama-completion, #19468 qwen35, #26838 Android CPU mask fix)
# Non richiede root. Scrive solo in $BuildDir.

param(
    [string]$LlamaSrc = "C:\AI\llama-openvino-build\llama.cpp",
    [string]$BuildDir = "C:\AI\aiandroid\build-android-armv8.0",
    [string]$NdkRoot = "C:\Android\ndk\28.2.13676358",
    [string]$CmakeExe = "C:\Android\cmake\4.1.2\bin\cmake.exe",
    [string]$NinjaExe = "",
    [int]$Jobs = 8
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $LlamaSrc)) { throw "LlamaSrc non trovato: $LlamaSrc" }
if (-not (Test-Path "$NdkRoot\build\cmake\android.toolchain.cmake")) { throw "NDK toolchain non trovato in: $NdkRoot" }
if (-not (Test-Path $CmakeExe)) { throw "CMake non trovato: $CmakeExe" }

if (-not $NinjaExe) {
    $sdkNinja = Join-Path (Split-Path $CmakeExe -Parent) "ninja.exe"
    if (Test-Path $sdkNinja) {
        $NinjaExe = $sdkNinja
    } else {
        $NinjaExe = (Get-Command ninja.exe -ErrorAction Stop).Source
    }
}

$commit = git -C $LlamaSrc rev-parse --short HEAD
Write-Host "=== Cross-build llama.cpp ($commit) -> arm64-v8a / ARMv8.0-A (Exynos 9611) ==="
Write-Host "  NDK:   $NdkRoot"
Write-Host "  CMake: $CmakeExe"
Write-Host "  Ninja: $NinjaExe"

if (Test-Path $BuildDir) {
    Remove-Item -Recurse -Force $BuildDir
}

& $CmakeExe `
    -S $LlamaSrc `
    -B $BuildDir `
    -G Ninja `
    "-DCMAKE_MAKE_PROGRAM=$NinjaExe" `
    "-DCMAKE_TOOLCHAIN_FILE=$NdkRoot\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a `
    -DANDROID_PLATFORM=android-28 `
    -DANDROID_STL=c++_static `
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
    -DCMAKE_BUILD_TYPE=Release `
    -DBUILD_SHARED_LIBS=OFF `
    -DGGML_NATIVE=OFF `
    -DGGML_CPU_ARM_ARCH=armv8-a `
    -DGGML_CPU_KLEIDIAI=OFF `
    -DGGML_OPENMP=OFF `
    -DGGML_LLAMAFILE=OFF `
    -DGGML_VULKAN=OFF `
    -DLLAMA_BUILD_TESTS=OFF `
    -DLLAMA_BUILD_EXAMPLES=OFF `
    -DLLAMA_BUILD_SERVER=OFF `
    -DLLAMA_BUILD_TOOLS=ON `
    "-DCMAKE_C_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73" `
    "-DCMAKE_CXX_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73"

if ($LASTEXITCODE -ne 0) { throw "CMake configure fallita (exit=$LASTEXITCODE)" }

& $CmakeExe --build $BuildDir --target llama-completion llama-bench -j $Jobs
if ($LASTEXITCODE -ne 0) { throw "Build fallita (exit=$LASTEXITCODE)" }

$binComp = Join-Path $BuildDir "bin\llama-completion"
$binBench = Join-Path $BuildDir "bin\llama-bench"
$stripExe = Join-Path $NdkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
if (Test-Path $stripExe) {
    & $stripExe $binComp $binBench
}
Write-Host "BUILD COMPLETATA (stripped):"
Get-Item $binComp, $binBench | Select-Object FullName, Length
