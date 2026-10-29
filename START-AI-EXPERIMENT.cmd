@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Genesis - Local AI experiment
if not exist "%~dp0scripts\ai-experiment.ps1" goto missingLauncher
echo Training a small shared policy on the local CPU. No cloud credits are used.
echo Results: runs\ai\local-imitation (unless -OutputDirectory is provided).
echo.
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\ai-experiment.ps1" %*
set "GENESIS_AI_EXIT=%ERRORLEVEL%"
echo.
if not "%GENESIS_AI_EXIT%"=="0" echo The experiment failed. Please copy the error shown above.
pause
exit /b %GENESIS_AI_EXIT%

:missingLauncher
echo Missing scripts\ai-experiment.ps1. Keep this launcher in the civilization project folder.
pause
exit /b 1
