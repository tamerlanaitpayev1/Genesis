@echo off
setlocal
for %%I in ("%~dp0..") do set "GENESIS_PROJECT=%%~fI"
set "JAVA_HOME=%GENESIS_PROJECT%\.tools\jdk-21.0.12.1+1"
set "GRADLE_USER_HOME=%GENESIS_PROJECT%\.tools\gradle-user-home"
set "TEMP=%GENESIS_PROJECT%\build\tool-tmp"
set "TMP=%TEMP%"
if not exist "%JAVA_HOME%\bin\javac.exe" (
  echo Genesis local JDK is missing. No software was downloaded.
  exit /b 2
)
rem Version is pinned to gradle/wrapper/gradle-wrapper.properties.
if not exist "%GENESIS_PROJECT%\.tools\gradle-8.12.1\bin\gradle.bat" (
  echo Genesis local Gradle 8.12.1 is missing. No software was downloaded.
  exit /b 2
)
if not exist "%TEMP%" mkdir "%TEMP%"
if not exist "%TEMP%" exit /b 2
pushd "%GENESIS_PROJECT%"
call "%GENESIS_PROJECT%\.tools\gradle-8.12.1\bin\gradle.bat" --offline --no-daemon --console=plain --max-workers=2 -Dorg.gradle.parallel=false "-Dorg.gradle.jvmargs=-Xmx768m -XX:ActiveProcessorCount=2 -Dfile.encoding=COMPAT" %*
set "GENESIS_GRADLE_EXIT=%ERRORLEVEL%"
popd
exit /b %GENESIS_GRADLE_EXIT%
