[CmdletBinding()]
param(
    [ValidateRange(1, 5000)][int]$Ticks = 400,
    [ValidatePattern('^\s*[+-]?[0-9]+(?:\s*,\s*[+-]?[0-9]+){0,7}\s*$')]
    [string]$Seeds = '1,2,3,4',
    [ValidateScript({
        if ([string]::IsNullOrWhiteSpace($_) -or $_ -match '[&|<>^%!"()\r\n]') {
            throw 'OutputDirectory must be a nonempty path without command-shell metacharacters.'
        }
        $true
    })]
    [string]$OutputDirectory = 'runs/environment/regional'
)

$ErrorActionPreference = 'Stop'
$environmentProjectRoot = Split-Path -Parent $PSScriptRoot
$environmentWrapper = Get-Content -LiteralPath (Join-Path $environmentProjectRoot 'gradle/wrapper/gradle-wrapper.properties') -Raw -Encoding UTF8
if ($environmentWrapper -notmatch '(?m)^\s*distributionUrl\s*=.*[/\\]gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\.zip\s*$') {
    throw 'Cannot identify the required local Gradle version.'
}
$environmentLocalGradle = Join-Path $environmentProjectRoot ('.tools/gradle-' + $Matches[1] + '/bin/gradle.bat')
if (-not (Test-Path -LiteralPath $environmentLocalGradle -PathType Leaf)) {
    throw 'Local Gradle is missing. This launcher requires the prepared project toolchain and does not download it.'
}
$environmentGradleArguments = @(
    '--offline', '--console=plain', '--no-daemon', '-PheadlessOnly', '--max-workers=2',
    '-Dorg.gradle.parallel=false', '-Dorg.gradle.jvmargs=-Xmx512m -Dfile.encoding=COMPAT',
    ':experiments:environmentExperiment',
    ('-PenvironmentTicks=' + $Ticks), ('-PenvironmentSeeds=' + $Seeds),
    ('-PenvironmentOutput=' + $OutputDirectory)
)
& (Join-Path $PSScriptRoot 'gradle.ps1') @environmentGradleArguments
exit $LASTEXITCODE
