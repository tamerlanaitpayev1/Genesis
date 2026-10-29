$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
# Keep Gradle caches, daemon state and temporary files inside this project.
# Existing dependencies can be copied here once; this does not install or download tools.
$env:GRADLE_USER_HOME = Join-Path $projectRoot '.tools/gradle-user-home'
$gradleTemp = Join-Path $projectRoot 'build/tool-tmp'
New-Item -ItemType Directory -Path $gradleTemp -Force | Out-Null
$env:TEMP = $gradleTemp
$env:TMP = $gradleTemp
$portableJdk = Join-Path $projectRoot '.tools/jdk-21.0.12.1+1'
if (Test-Path -LiteralPath (Join-Path $portableJdk 'bin/javac.exe')) {
    $env:JAVA_HOME = $portableJdk
}
if (-not $env:JAVA_HOME -or -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) {
    throw 'Set JAVA_HOME to a Java 21 JDK, or run .\scripts\setup.ps1 first.'
}
$gradleLauncher = Join-Path $projectRoot 'gradlew.bat'
$wrapperProperties = Join-Path $projectRoot 'gradle/wrapper/gradle-wrapper.properties'
if (Test-Path -LiteralPath $wrapperProperties -PathType Leaf) {
    $wrapperConfig = Get-Content -LiteralPath $wrapperProperties -Raw -Encoding UTF8
    if ($wrapperConfig -match '(?m)^\s*distributionUrl\s*=.*[/\\]gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\.zip\s*$') {
        # --offline does not prevent the wrapper from bootstrapping Gradle itself.
        # Reuse only the locally installed version declared by this project's wrapper.
        $portableGradle = Join-Path $projectRoot ('.tools/gradle-' + $Matches[1] + '/bin/gradle.bat')
        if (Test-Path -LiteralPath $portableGradle -PathType Leaf) { $gradleLauncher = $portableGradle }
    }
}
Push-Location $projectRoot
try {
    & $gradleLauncher @args
    $gradleExitCode = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $gradleExitCode
