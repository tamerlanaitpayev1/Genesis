[CmdletBinding()]
param(
    [ValidateRange(1, 1000000)][int]$Ticks = 20000,
    [long]$Seed = 1,
    [ValidateSet('NORMAL', 'DROUGHT')][string]$Regime = 'NORMAL',
    [ValidateScript({
        if ([string]::IsNullOrWhiteSpace($_) -or $_ -match '[&|<>^%!"()\r\n]') {
            throw 'OutputDirectory must be a nonempty path without command-shell metacharacters.'
        }
        $true
    })]
    [string]$OutputDirectory = 'runs/trial/current',
    [ValidateScript({
        if ($_ -and ([string]::IsNullOrWhiteSpace($_) -or $_ -match '[&|<>^%!"()\r\n]')) {
            throw 'Resume must be a snapshot path without command-shell metacharacters.'
        }
        $true
    })]
    [string]$Resume = '',
    [ValidateRange(100, 100000)][int]$CheckpointEvery = 1000,
    [ValidateRange(0, 1000)][int]$PaceMs = 0
)

$ErrorActionPreference = 'Stop'
if ($PSBoundParameters.ContainsKey('Resume') -and [string]::IsNullOrWhiteSpace($Resume)) {
    throw 'Resume requires a nonempty snapshot path.'
}
if ($Resume -and ($PSBoundParameters.ContainsKey('Seed') -or $PSBoundParameters.ContainsKey('Regime'))) {
    throw 'Resume restores seed and regime from the snapshot. Do not combine -Resume with -Seed or -Regime.'
}
# Offline mode does not prevent a missing wrapper distribution from downloading.
# Require the already prepared local distribution before invoking any batch launcher.
$trialProjectRoot = Split-Path -Parent $PSScriptRoot
$trialWrapperConfig = Get-Content -LiteralPath (Join-Path $trialProjectRoot 'gradle/wrapper/gradle-wrapper.properties') -Raw -Encoding UTF8
if ($trialWrapperConfig -notmatch '(?m)^\s*distributionUrl\s*=.*[/\\]gradle-([0-9][A-Za-z0-9.-]*)-(?:bin|all)\.zip\s*$') {
    throw 'Cannot identify the required local Gradle version.'
}
$trialLocalGradle = Join-Path $trialProjectRoot ('.tools/gradle-' + $Matches[1] + '/bin/gradle.bat')
if (-not (Test-Path -LiteralPath $trialLocalGradle -PathType Leaf)) {
    throw 'Local Gradle is missing. This launcher requires the prepared project toolchain and does not download it.'
}
$trialGradleArguments = @(
    '--offline', '--console=plain', '--no-daemon', '-PheadlessOnly', '--max-workers=2',
    '-Dorg.gradle.parallel=false', '-Dorg.gradle.jvmargs=-Xmx512m -XX:ActiveProcessorCount=2 -Dfile.encoding=COMPAT',
    ':experiments:trial',
    ('-PtrialTicks=' + $Ticks),
    ('-PtrialOutput=' + $OutputDirectory), ('-PtrialCheckpointEvery=' + $CheckpointEvery),
    ('-PtrialPaceMs=' + $PaceMs)
)
if ($Resume) {
    $trialGradleArguments += ('-PtrialResume=' + $Resume)
}
if (-not $Resume) {
    $trialGradleArguments += ('-PtrialSeed=' + $Seed)
    $trialGradleArguments += ('-PtrialRegime=' + $Regime.ToUpperInvariant())
}
& (Join-Path $PSScriptRoot 'gradle.ps1') @trialGradleArguments
exit $LASTEXITCODE
