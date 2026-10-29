[CmdletBinding()]
param(
    [ValidateRange(1, 10000)][int]$Ticks = 1000,
    [ValidatePattern('^\s*[+-]?[0-9]+(?:\s*,\s*[+-]?[0-9]+){0,7}\s*$')]
    [string]$Seeds = '1,2,3,4',
    [ValidateScript({
        if ([string]::IsNullOrWhiteSpace($_) -or $_ -match '[&|<>^%!"()\r\n]') {
            throw 'OutputDirectory must be a nonempty path without command-shell metacharacters.'
        }
        $true
    })]
    [string]$OutputDirectory = 'runs/social/ten-strangers'
)

$ErrorActionPreference = 'Stop'
# --offline does not stop Gradle's wrapper from downloading Gradle itself.
# Require the prepared portable distribution before crossing the .bat boundary.
$socialProjectRoot = Split-Path -Parent $PSScriptRoot
$socialWrapperConfig = Get-Content -LiteralPath (Join-Path $socialProjectRoot 'gradle/wrapper/gradle-wrapper.properties') -Raw -Encoding UTF8
if ($socialWrapperConfig -notmatch '(?m)^\s*distributionUrl\s*=.*[/\\]gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\.zip\s*$') {
    throw 'Cannot identify the required local Gradle version.'
}
$socialLocalGradle = Join-Path $socialProjectRoot ('.tools/gradle-' + $Matches[1] + '/bin/gradle.bat')
if (-not (Test-Path -LiteralPath $socialLocalGradle -PathType Leaf)) {
    throw 'Local Gradle is missing. This launcher requires the prepared project toolchain and does not download it.'
}
$socialGradleArguments = @(
    '--offline', '--console=plain', '--no-daemon', '-PheadlessOnly', '--max-workers=2',
    '-Dorg.gradle.parallel=false', '-Dorg.gradle.jvmargs=-Xmx512m -Dfile.encoding=COMPAT',
    ':experiments:socialExperiment',
    ('-PsocialTicks=' + $Ticks), ('-PsocialSeeds=' + $Seeds), ('-PsocialOutput=' + $OutputDirectory)
)
& (Join-Path $PSScriptRoot 'gradle.ps1') @socialGradleArguments
exit $LASTEXITCODE
