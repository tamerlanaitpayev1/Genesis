$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$portableJdk = Join-Path $projectRoot '.tools/jdk-21.0.12.1+1'
if (Test-Path -LiteralPath (Join-Path $portableJdk 'bin/javac.exe')) {
    $env:JAVA_HOME = $portableJdk
}
if (-not $env:JAVA_HOME -or -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) {
    throw 'Set JAVA_HOME to a Java 21 JDK, or run .\scripts\setup.ps1 first.'
}
Push-Location $projectRoot
try {
    & (Join-Path $projectRoot 'gradlew.bat') @args
    $gradleExitCode = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $gradleExitCode
