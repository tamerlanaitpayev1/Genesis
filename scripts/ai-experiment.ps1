[CmdletBinding()]
param(
    [ValidateRange(1, 10000)][int]$Ticks = 1200,
    [ValidateRange(1, 20000)][int]$EvaluationTicks = 1200,
    [ValidateRange(1, 100)][int]$Epochs = 30,
    [ValidateRange(100, 50000)][int]$MaxSamples = 12000,
    [double]$LearningRate = 0.03,
    [string]$TrainSeeds = '1,2,3,4,5,6,7,8',
    [string]$HoldoutSeeds = '101,102,103,104',
    [string]$OutputDirectory = 'runs/ai/local-imitation'
)

$ErrorActionPreference = 'Stop'
# Pass individual Gradle properties, avoiding nested --args quoting in Windows PowerShell.
$aiOptions = [ordered]@{
    aiTicks = $Ticks
    aiEvalTicks = $EvaluationTicks
    aiEpochs = $Epochs
    aiMaxSamples = $MaxSamples
    aiLearningRate = $LearningRate.ToString([System.Globalization.CultureInfo]::InvariantCulture)
    aiTrainSeeds = $TrainSeeds
    aiHoldoutSeeds = $HoldoutSeeds
    aiOutput = $OutputDirectory
}
$aiGradleArguments = @(
    '--offline', '--console=plain', '--no-daemon', '-PheadlessOnly', '--max-workers=2',
    '-Dorg.gradle.parallel=false', '-Dorg.gradle.jvmargs=-Xmx512m -Dfile.encoding=COMPAT',
    ':experiments:aiExperiment'
)
foreach ($aiOption in $aiOptions.GetEnumerator()) {
    $aiGradleArguments += '-P' + $aiOption.Key + '=' + $aiOption.Value
}
& (Join-Path $PSScriptRoot 'gradle.ps1') @aiGradleArguments
exit $LASTEXITCODE
