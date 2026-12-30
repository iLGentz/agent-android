# Deploy completo Fase 3 (Process 1 APK + Process 2 libagent_worker.so + modello GGUF esterno) su Samsung Galaxy A51.
# Nessun root richiesto. Scrive in /sdcard/Android/data/com.aiandroid.agent/files/models/.

param(
    [string]$AdbExe = "C:\Android\platform-tools\adb.exe",
    [string]$Aapt2Exe = "C:\Android\build-tools\36.0.0\aapt2.exe",
    [string]$ModelLocal = "C:\AI\models\a51\LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf",
    [switch]$RebuildWorker
)

$ErrorActionPreference = "Stop"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$root = "C:\AI\aiandroid"
$pkg = "com.aiandroid.agent"
$jniWorker = Join-Path $root "app\src\main\jniLibs\arm64-v8a\libagent_worker.so"

if ($RebuildWorker -or -not (Test-Path $jniWorker)) {
    Write-Host "=== [1/5] Cross-build libagent_worker.so (ARMv8.0-A) ==="
    & powershell -ExecutionPolicy Bypass -File (Join-Path $root "native_worker\tools\build_worker_ndk_a51.ps1")
    if ($LASTEXITCODE -ne 0) { throw "Build worker fallita" }
} else {
    Write-Host "=== [1/5] libagent_worker.so gia presente in jniLibs ($(Get-Item $jniWorker | ForEach-Object Length) B) ==="
}

Write-Host "=== [2/5] Unit test JVM + assembleDebug APK ==="
Push-Location $root
try {
    & .\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle build/test fallita" }
} finally {
    Pop-Location
}

$apk = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"
Write-Host "=== [3/5] Audit permessi (zero INTERNET) e presenza libagent_worker.so nell'APK ==="
$perms = & $Aapt2Exe dump permissions $apk
Write-Output $perms
if ($perms -match "INTERNET") { throw "ERRORE SICUREZZA: permesso INTERNET presente nell'APK!" }

python -c "
import zipfile, sys
z = zipfile.ZipFile(r'$apk')
names = [n for n in z.namelist() if 'libagent_worker.so' in n or 'libagent_asr.so' in n or 'action.gbnf' in n]
print('APK EMBEDDED:', names)
assert any('lib/arm64-v8a/libagent_worker.so' == n for n in names), 'Missing libagent_worker.so in APK!'
assert any('lib/arm64-v8a/libagent_asr.so' == n for n in names), 'Missing libagent_asr.so in APK!'
assert any('assets/grammars/action.gbnf' == n for n in names), 'Missing action.gbnf in APK!'
"
if ($LASTEXITCODE -ne 0) { throw "Audit contenuto APK fallito" }

Write-Host "=== [4/5] Installazione APK + permessi runtime + AccessibilityService ==="
& $AdbExe install -r $apk
if ($LASTEXITCODE -ne 0) { throw "adb install fallita" }
& $AdbExe shell "pm grant $pkg android.permission.POST_NOTIFICATIONS 2>&1" | Out-Null
& $AdbExe shell "pm grant $pkg android.permission.RECORD_AUDIO 2>&1" | Out-Null
& $AdbExe shell "dumpsys deviceidle whitelist +$pkg 2>&1" | Out-Null
& $AdbExe shell "settings put secure enabled_accessibility_services '$pkg/$pkg.accessibility.AgentAccessibilityService'"
& $AdbExe shell "settings put secure accessibility_enabled 1"

Write-Host "=== [5/5] Staging modello GGUF in app external models dir (no root) ==="
# Avvia l'app una volta così crea files/models con UID proprietario su FUSE
& $AdbExe shell "am start -n $pkg/$pkg.ui.MainActivity" | Out-Null
Start-Sleep -Seconds 2
$remoteModelsDir = "/sdcard/Android/data/$pkg/files/models"
$modelFileName = Split-Path $ModelLocal -Leaf
$remoteModel = "$remoteModelsDir/$modelFileName"
& $AdbExe shell "mkdir -p $remoteModelsDir && chmod 0775 $remoteModelsDir 2>/dev/null || true" | Out-Null

if (Test-Path $ModelLocal) {
    $localSize = (Get-Item $ModelLocal).Length
    $remoteSize = ((& $AdbExe shell "stat -c %s $remoteModel 2>/dev/null") | Out-String).Trim()
    if ($remoteSize -ne "$localSize") {
        $tmpBenchModel = "/data/local/tmp/aiandroid_bench/$modelFileName"
        $tmpSize = ((& $AdbExe shell "stat -c %s $tmpBenchModel 2>/dev/null") | Out-String).Trim()
        if ($tmpSize -eq "$localSize") {
            Write-Host "Copia on-device da $tmpBenchModel -> $remoteModel..."
            & $AdbExe shell "cp $tmpBenchModel $remoteModel && chmod 0664 $remoteModel"
        } else {
            Write-Host "Push via ADB da $ModelLocal -> $remoteModel..."
            & $AdbExe push $ModelLocal $remoteModel
            & $AdbExe shell "chmod 0664 $remoteModel 2>/dev/null || true" | Out-Null
        }
    } else {
        & $AdbExe shell "chmod 0664 $remoteModel 2>/dev/null || true" | Out-Null
        Write-Host "Modello gia presente in $remoteModel ($remoteSize B)"
    }
} else {
    Write-Warning "Modello locale non trovato: $ModelLocal (caricalo manualmente in $remoteModelsDir)"
}

Write-Host "=== DEPLOY FASE 3 COMPLETATO ==="
