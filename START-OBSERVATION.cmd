@echo off
setlocal
pushd "%~dp0"
echo Starting the isolated Genesis observation profile. Other saved worlds are unchanged.
call scripts\gradle-local.cmd -I scripts/observer-client.gradle :minecraft-mod:runClient
set "GENESIS_OBSERVER_EXIT=%ERRORLEVEL%"
popd
if not "%GENESIS_OBSERVER_EXIT%"=="0" pause
exit /b %GENESIS_OBSERVER_EXIT%
