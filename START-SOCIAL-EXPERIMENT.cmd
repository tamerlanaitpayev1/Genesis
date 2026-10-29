@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Genesis - Ten strangers
if not exist "%~dp0scripts\social-experiment.ps1" goto missingLauncher
echo Running the local social experiment with ten residents.
echo Comparing plentiful/scarce resources and social memory on/off.
echo No Minecraft, downloads or cloud credits are used.
echo Results: runs\social\ten-strangers unless -OutputDirectory is provided.
echo Open observer.html in that folder to inspect each resident.
echo.
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\social-experiment.ps1" %*
set "GENESIS_SOCIAL_EXIT=%ERRORLEVEL%"
echo.
if not "%GENESIS_SOCIAL_EXIT%"=="0" echo The experiment failed. Please copy the error shown above.
pause
exit /b %GENESIS_SOCIAL_EXIT%

:missingLauncher
echo Missing scripts\social-experiment.ps1. Keep this launcher in the civilization project folder.
pause
exit /b 1
