# Cross-compila libagent_asr.so (whisper.cpp v1.9.6) per Samsung Galaxy A51 (Exynos 9611 / ARMv8.0-A).
# Copia automaticamente libagent_asr.so (stripped) in app/src/main/jniLibs/arm64-v8a/.
# Non richiede root. Scrive solo in $BuildDir e app/src/main/jniLibs/arm64-v8a.

param(
    [string]$AsrSrc = "C:\AI\aiandroid\native_asr",
    [string]$WhisperSrc = "C:\AI\whisper.cpp",
    [string]$BuildDir = "C:\AI\aiandroid\build-asr-armv8.0",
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

$commit = git -C $WhisperSrc rev-parse --short HEAD
Write-Host "=== Cross-build Native ASR (whisper.cpp $commit) -> arm64-v8a / ARMv8.0-A ==="

if ($Clean -and (Test-Path $BuildDir)) { Remove-Item -Recurse -Force $BuildDir }

if (-not (Test-Path (Join-Path $BuildDir "build.ninja"))) {
    & $CmakeExe `
        -S $AsrSrc `
        -B $BuildDir `
        -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$ninjaExe" `
        "-DCMAKE_TOOLCHAIN_FILE=$NdkRoot\build\cmake\android.toolchain.cmake" `
        -DANDROID_ABI=arm64-v8a `
        -DANDROID_PLATFORM=android-28 `
        -DANDROID_STL=c++_static `
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
        -DCMAKE_BUILD_TYPE=Release `
        "-DWHISPER_CPP_DIR=$WhisperSrc" `
        "-DCMAKE_C_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73" `
        "-DCMAKE_CXX_FLAGS=-O3 -march=armv8-a -mtune=cortex-a73"

    if ($LASTEXITCODE -ne 0) { throw "CMake configure fallita (exit=$LASTEXITCODE)" }
}

& $CmakeExe --build $BuildDir --target agent_asr -j $Jobs
if ($LASTEXITCODE -ne 0) { throw "Build ASR fallita (exit=$LASTEXITCODE)" }

$asrBin = Join-Path $BuildDir "libagent_asr.so"
if (Test-Path $stripExe) {
    & $stripExe $asrBin
}

Write-Host "=== Verifica ELF libagent_asr.so ==="
& $readelfExe -h $asrBin | Select-String -Pattern "Type:|Machine:"
& $readelfExe -d $asrBin | Select-String -Pattern "NEEDED"
& $readelfExe -l $asrBin | Select-String -Pattern "LOAD"

New-Item -ItemType Directory -Force -Path $JniOutDir | Out-Null
Copy-Item -Force $asrBin (Join-Path $JniOutDir "libagent_asr.so")

Write-Host "BUILD ASR COMPLETATA:"
Get-Item $asrBin, (Join-Path $JniOutDir "libagent_asr.so") | Select-Object FullName, Length
