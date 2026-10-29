@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0"
if not exist "runs\playable-settlement-client-20261024\saves\Genesis Playable Trial 2026-10-24\level.dat" (
  echo The prepared Genesis trial world is missing. No world will be downloaded or replaced.
  popd
  pause
  exit /b 2
)
echo Opening the separate Genesis trial profile. Choose its saved world, then press G.
echo The settlement loads paused. Resume it in the Genesis panel.
call scripts\gradle-local.cmd -I scripts/playtest-client.gradle :minecraft-mod:runClient
set "GENESIS_PLAYTEST_EXIT=%ERRORLEVEL%"
popd
if not "%GENESIS_PLAYTEST_EXIT%"=="0" pause
exit /b %GENESIS_PLAYTEST_EXIT%
