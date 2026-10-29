$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent $PSScriptRoot
foreach ($language in @('ru_ru', 'en_us')) {
    $path = Join-Path $taskRoot "minecraft-mod/src/main/resources/assets/genesis/lang/$language.json"
    $entries = [ordered]@{}
    $current = Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
    foreach ($property in $current.PSObject.Properties) { $entries[$property.Name] = $property.Value }
    foreach ($manifest in @('ui-machine-localization.json', 'ui-guide-localization.json')) {
        $source = Get-Content -LiteralPath (Join-Path $PSScriptRoot $manifest) -Raw -Encoding UTF8 | ConvertFrom-Json
        foreach ($property in $source.$language.PSObject.Properties) { $entries[$property.Name] = $property.Value }
    }
    [IO.File]::WriteAllText($path, ($entries | ConvertTo-Json -Depth 5) + "`n", [Text.UTF8Encoding]::new($false))
}
Write-Output 'Genesis UI translations synchronized (ru_ru, en_us).'
