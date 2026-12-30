@echo off
setlocal enabledelayedexpansion
REM Push degli script MVP Termux + grammatica GBNF su Galaxy A51 via ADB.
REM Nessun root richiesto. Scrive solo in /sdcard/aiandroid_mvp.

set "SCRIPT_DIR=%~dp0"
set "ROOT_DIR=%SCRIPT_DIR%..\.."
set "REMOTE_DIR=/sdcard/aiandroid_mvp"

set "ADB=adb"
where adb >nul 2>&1
if errorlevel 1 (
    if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" (
        set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
    ) else if exist "C:\Android\platform-tools\adb.exe" (
        set "ADB=C:\Android\platform-tools\adb.exe"
    ) else (
        echo ERRORE: adb non trovato nel PATH o in ANDROID_HOME\platform-tools.
        exit /b 1
    )
)

echo [1/3] Verifica dispositivo ADB (%ADB%)...
"%ADB%" get-state >nul 2>&1
if errorlevel 1 (
    echo ERRORE: nessun dispositivo ADB connesso o autorizzato.
    exit /b 1
)

echo [2/3] Creazione directory %REMOTE_DIR% e push file...
"%ADB%" shell "mkdir -p %REMOTE_DIR%"
"%ADB%" push "%SCRIPT_DIR%build_llama_termux.sh" "%REMOTE_DIR%/build_llama_termux.sh"
"%ADB%" push "%SCRIPT_DIR%prune_ui.py" "%REMOTE_DIR%/prune_ui.py"
"%ADB%" push "%SCRIPT_DIR%benchmark_a51.sh" "%REMOTE_DIR%/benchmark_a51.sh"
"%ADB%" push "%SCRIPT_DIR%sample_spotify_dump.xml" "%REMOTE_DIR%/sample_spotify_dump.xml"
"%ADB%" push "%ROOT_DIR%\specs\action.gbnf" "%REMOTE_DIR%/action.gbnf"

echo [3/3] Istruzioni da eseguire in Termux sul Galaxy A51:
echo   mkdir -p ~/aiandroid_mvp ^&^& cp /sdcard/aiandroid_mvp/* ~/aiandroid_mvp/
echo   cd ~/aiandroid_mvp ^&^& chmod +x build_llama_termux.sh benchmark_a51.sh prune_ui.py
echo   ./build_llama_termux.sh
echo   ./benchmark_a51.sh --model ~/models/LFM2.5-1.2B-Instruct-QAD-Q4_0.gguf --profile lfm25 --xml ./sample_spotify_dump.xml
endlocal
