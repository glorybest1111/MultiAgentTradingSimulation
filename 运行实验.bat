@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
echo [Launcher] Folder: %CD%

if not exist "scripts\run.ps1" goto nofiles

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\run.ps1" main
set "RC=%errorlevel%"
goto done

:nofiles
echo [ERROR] scripts\run.ps1 not found. Please extract the WHOLE zip archive first.
set "RC=1"
goto done

:done
echo.
echo [Launcher] Exit code: %RC%
echo [Launcher] If the experiments did not run, send a screenshot of this window.
echo [Launcher] JDK 25 required: https://adoptium.net
pause
exit /b %RC%
