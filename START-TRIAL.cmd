@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Genesis - Settlement trial
if not exist "%~dp0scripts\trial.ps1" goto missingLauncher
echo Starting one local settlement trial. New runs begin with ten residents.
echo No Minecraft, downloads or cloud credits are used.
echo Default results: runs\trial\current
echo Open observer.html in the output folder to inspect the settlement.
echo Create a file named STOP in that folder for a saved stop.
echo Existing results are protected; use -OutputDirectory for a new run.
echo.
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\trial.ps1" %*
set "GENESIS_TRIAL_EXIT=%ERRORLEVEL%"
echo.
if not "%GENESIS_TRIAL_EXIT%"=="0" echo The trial failed. Please copy the error shown above.
pause
exit /b %GENESIS_TRIAL_EXIT%

:missingLauncher
echo Missing scripts\trial.ps1. Keep this launcher in the civilization project folder.
pause
exit /b 1
