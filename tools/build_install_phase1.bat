@echo off
setlocal
REM Build + Unit Test + Install APK Fase 1 su Samsung Galaxy A51 (Android 16 / API 36).
REM Nessun root richiesto. Usa JDK 17 esplicito (bypass eventuale JAVA_HOME errato di sistema).

set "ROOT_DIR=%~dp0.."
set "JAVA_HOME=C:\Program Files\Java\jdk-17"
set "ADB=C:\Android\platform-tools\adb.exe"

pushd "%ROOT_DIR%"
echo [1/3] Esecuzione unit test JVM + assembleDebug...
call gradlew.bat testDebugUnitTest assembleDebug
if errorlevel 1 (
    popd
    exit /b 1
)

echo [2/3] Verifica assenza permesso INTERNET nell'APK compilato...
set "AAPT2=C:\Android\build-tools\36.0.0\aapt2.exe"
"%AAPT2%" dump permissions "app\build\outputs\apk\debug\app-debug.apk" | findstr /I "INTERNET" >nul
if not errorlevel 1 (
    echo ERRORE CRITICO: permesso INTERNET trovato nell'APK!
    popd
    exit /b 1
)
echo OK: zero permesso INTERNET nel Manifest finale.

echo [3/3] Installazione su dispositivo ADB...
"%ADB%" install -r "app\build\outputs\apk\debug\app-debug.apk"
popd
endlocal
