@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Genesis - Nature and settlement
if not exist "%~dp0scripts\environment-experiment.ps1" goto missingLauncher
echo Running the regional rainfall, food, health and migration experiment.
echo Uses local CPU and the prepared offline toolchain. No cloud credits.
echo After completion, open runs\environment\regional\observer.html
echo (or observer.html in your custom -OutputDirectory).
echo.
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\environment-experiment.ps1" %*
set "GENESIS_ENVIRONMENT_EXIT=%ERRORLEVEL%"
echo.
if not "%GENESIS_ENVIRONMENT_EXIT%"=="0" echo The experiment failed. Please copy the error shown above.
pause
exit /b %GENESIS_ENVIRONMENT_EXIT%

:missingLauncher
echo Missing scripts\environment-experiment.ps1. Keep this launcher in the project folder.
pause
exit /b 1
