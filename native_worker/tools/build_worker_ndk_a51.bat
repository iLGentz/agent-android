@echo off
setlocal
REM Build rapido di Process 2 (libagent_worker.so ARMv8.0-A) via PowerShell + Android NDK r28.
powershell -ExecutionPolicy Bypass -File "%~dp0build_worker_ndk_a51.ps1" %*
endlocal
