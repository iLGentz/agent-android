@echo off
setlocal
set SCRIPT=%~dp0mappatore_dela.py

:MENU
echo.
echo === Mappatore_dela (Offline Agent Playbook Tool) ===
echo 1. Scan app launcher sul telefono
echo 2. Sync guidato (scan -^> map -^> generate -^> validate -^> push)
echo 3. Map singola app
echo 4. Generate playbook con OpenCode
echo 5. Validate candidati locali
echo 6. Push playbook sul telefono
echo 0. Esci
set "CHOICE="
set /p CHOICE=Scelta: 
if not defined CHOICE exit /b 0
set "CHOICE=%CHOICE: =%"

if "%CHOICE%"=="1" (
    python "%SCRIPT%" scan
    goto MENU
)
if "%CHOICE%"=="2" (
    python "%SCRIPT%" sync
    goto MENU
)
if "%CHOICE%"=="3" (
    set /p PKG=Package name: 
    python "%SCRIPT%" map %PKG%
    goto MENU
)
if "%CHOICE%"=="4" (
    set /p PKG=Package name: 
    python "%SCRIPT%" generate %PKG%
    goto MENU
)
if "%CHOICE%"=="5" (
    set /p PKG=Package name: 
    python "%SCRIPT%" validate %PKG%
    goto MENU
)
if "%CHOICE%"=="6" (
    set /p PKG=Package name: 
    python "%SCRIPT%" push %PKG%
    goto MENU
)
if "%CHOICE%"=="0" exit /b 0
goto MENU
