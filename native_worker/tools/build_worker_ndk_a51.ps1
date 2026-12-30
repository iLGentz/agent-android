# Cross-compila Process 2 (libagent_worker.so + uds_probe) per Samsung Galaxy A51 (Exynos 9611 / ARMv8.0-A).
# Copia automaticamente libagent_worker.so (stripped) in app/src/main/jniLibs/arm64-v8a/ pronto per Fase 3.
# Baseline: NDK 28.2.13676358, CMake 4.1.2, Ninja, llama.cpp d2f83055d.
# Non richiede root. Scrive solo in $BuildDir e app/src/main/jniLibs/arm64-v8a.

param(
    [string]$WorkerSrc = "C:\AI\aiandroid\native_worker",
    [string]$LlamaSrc = "C:\AI\llama-openvino-build\llama.cpp",
    [string]$BuildDir = "C:\AI\aiandroid\build-worker-armv8.0",
    [string]$NdkRoot = "C:\Android\ndk\28.2.13676358",
    [string]$CmakeExe = "C:\Android\cmake\4.1.2\bin\cmake.exe",
    [string]$JniOutDir = "C:\AI\aiandroid\app\src\main\jniLibs\arm64-v8a",
    [int]$Jobs = 8,
    [switch]$Clean
)

$ErrorActionPreference = "Stop"

$ninjaExe = Join-Path (Split-Path $CmakeExe -Parent) "ninja.exe"
if (-not (Test-Path $ninjaExe)) { $ninjaExe = (Get-Command ninja.exe -ErrorAction Stop).Source }
$stripExe = Join-Path $NdkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
$readelfExe = Join-Path $NdkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"

$commit = git -C $LlamaSrc rev-parse --short HEAD
Write-Host "=== Cross-build Native Worker (llama.cpp $commit) -> arm64-v8a / ARMv8.0-A ==="

if ($Clean -and (Test-Path $BuildDir)) { Remove-Item -Recurse -Force $BuildDir }

if (-not (Test-Path (Join-Path $BuildDir "build.ninja"))) {
    & $CmakeExe `
        -S $WorkerSrc `
        -B $BuildDir `
        -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$ninjaExe" `
        "-DCMAKE_TOOLCHAIN_FILE=$NdkRoot\build\cmake\android.toolchain.cmake" `
        -DANDROID_ABI=arm64-v8a `
        -DANDROID_PLATFORM=android-28 `
        -DANDROID_STL=c++_static `
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
        -DCMAKE_BUILD_TYPE=Release `
        "-DLLAMA_CPP_DIR=$LlamaSrc" `
        "-DCMAKE_C_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73" `
        "-DCMAKE_CXX_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73"

    if ($LASTEXITCODE -ne 0) { throw "CMake configure fallita (exit=$LASTEXITCODE)" }
}

& $CmakeExe --build $BuildDir --target agent_worker uds_probe -j $Jobs
if ($LASTEXITCODE -ne 0) { throw "Build fallita (exit=$LASTEXITCODE)" }

$workerBin = Join-Path $BuildDir "libagent_worker.so"
$probeBin = Join-Path $BuildDir "uds_probe"

if (Test-Path $stripExe) {
    & $stripExe $workerBin $probeBin
}

# Verifica ELF header: PIE (DYN), AArch64, allineamento 16 KB (0x4000), nessuna dipendenza libomp
Write-Host "=== Verifica ELF libagent_worker.so ==="
& $readelfExe -h $workerBin | Select-String -Pattern "Type:|Machine:"
& $readelfExe -d $workerBin | Select-String -Pattern "NEEDED"
& $readelfExe -l $workerBin | Select-String -Pattern "LOAD"

New-Item -ItemType Directory -Force -Path $JniOutDir | Out-Null
Copy-Item -Force $workerBin (Join-Path $JniOutDir "libagent_worker.so")

Write-Host "BUILD WORKER COMPLETATA:"
Get-Item $workerBin, $probeBin, (Join-Path $JniOutDir "libagent_worker.so") | Select-Object FullName, Length
