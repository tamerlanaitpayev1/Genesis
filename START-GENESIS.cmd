@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Genesis - Minecraft 1.21.1
if not exist "%~dp0scripts\gradle-local.cmd" goto missingLauncher
echo Starting Minecraft 1.21.1 with Genesis using cached files.
echo Keep this window open while playing. The first window may take a minute.
echo.
call "%~dp0scripts\gradle-local.cmd" -I scripts/bounded-client.gradle :minecraft-mod:runClient %*
set "GENESIS_LAUNCH_EXIT=%ERRORLEVEL%"
if "%GENESIS_LAUNCH_EXIT%"=="0" exit /b 0
echo.
echo Genesis could not start. Please copy the error shown above.
pause
exit /b %GENESIS_LAUNCH_EXIT%

:missingLauncher
echo Missing scripts\gradle-local.cmd. Keep this launcher in the civilization project folder.
pause
exit /b 1
