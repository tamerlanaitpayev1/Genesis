@echo off
setlocal
for %%I in ("%~dp0..") do set "GENESIS_READINESS_PROJECT=%%~fI"
set "GENESIS_READINESS_PYTHON=%LOCALAPPDATA%\Python\pythoncore-3.14-64\python.exe"
if not exist "%GENESIS_READINESS_PYTHON%" (
  echo Prepared Python is missing. No software was installed. Run scripts/readiness.py with an existing Python 3.11 or newer.
  exit /b 2
)
pushd "%GENESIS_READINESS_PROJECT%"
"%GENESIS_READINESS_PYTHON%" -B "%GENESIS_READINESS_PROJECT%\scripts\readiness.py" %*
set "GENESIS_READINESS_EXIT=%ERRORLEVEL%"
popd
exit /b %GENESIS_READINESS_EXIT%
