$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$toolsDirectory = Join-Path $projectRoot '.tools'
$jdkDirectory = Join-Path $toolsDirectory 'jdk-21.0.12.1+1'
if (Test-Path -LiteralPath (Join-Path $jdkDirectory 'bin/javac.exe')) {
    Write-Output "Java 21 is ready: $jdkDirectory"
    exit 0
}
New-Item -ItemType Directory -Path $toolsDirectory -Force | Out-Null
$archivePath = Join-Path $toolsDirectory 'temurin-21.zip'
$downloadUrl = 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_x64_windows_hotspot_21.0.12.1_1.zip'
$expectedHash = 'f9d6e191ab098c0d416e7d588a24420a8621cd2f4720dab2459b8b7b2d2d8b4e'
if (-not (Test-Path -LiteralPath $archivePath)) {
    Write-Output 'Downloading portable Eclipse Temurin Java 21 into .tools (no system changes)...'
    $ProgressPreference = 'SilentlyContinue'
    Invoke-WebRequest -UseBasicParsing -Uri $downloadUrl -OutFile $archivePath
}
if ((Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expectedHash) {
    throw "Java archive checksum mismatch. Remove $archivePath and retry."
}
Expand-Archive -LiteralPath $archivePath -DestinationPath $toolsDirectory -Force
if (-not (Test-Path -LiteralPath (Join-Path $jdkDirectory 'bin/javac.exe'))) {
    throw 'The expected Java 21 installation was not found after extraction.'
}
Write-Output "Java 21 is ready. Run .\scripts\gradle.ps1 -PheadlessOnly test"
