<#
.SYNOPSIS
Generates Genesis' own low-poly factory geometry using already cached Minecraft textures.
.NOTES
No downloads, dependencies, Java generation, recipes or runtime changes. Run after sync-factory-content.ps1.
The north face (negative Z) is the front. Geometry is static, not a machine-state display.
#>
[CmdletBinding()]
param([string]$VanillaClientJar = '', [switch]$CheckOnly, [switch]$Preview)
$ErrorActionPreference = 'Stop'
$modelProject = Split-Path -Parent $PSScriptRoot
$modelAssets = Join-Path $modelProject 'minecraft-mod/src/main/resources/assets/genesis'
$modelUtf8 = [System.Text.UTF8Encoding]::new($false)
if (-not $VanillaClientJar) {
    $cacheRoot = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle' }
    $VanillaClientJar = Join-Path $cacheRoot 'caches/fabric-loom/1.21.1/minecraft-client.jar'
    if (-not (Test-Path -LiteralPath $VanillaClientJar -PathType Leaf)) {
        # A restricted worker can have a different profile while sharing the owner's workspace/cache.
        $workspaceCache = Join-Path (Split-Path -Parent $modelProject) '.gradle/caches/fabric-loom/1.21.1/minecraft-client.jar'
        if (Test-Path -LiteralPath $workspaceCache -PathType Leaf) { $VanillaClientJar = $workspaceCache }
    }
}
if (-not (Test-Path -LiteralPath $VanillaClientJar -PathType Leaf)) { throw 'Cached Minecraft 1.21.1 client JAR required; this script never downloads it.' }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$modelVanilla = [System.IO.Compression.ZipFile]::OpenRead($VanillaClientJar)
$palette = [ordered]@{
    dark='gray_concrete'; black='black_concrete'; steel='iron_block'; body='smooth_stone'; copper='copper_block'
    white='white_concrete'; blue='cyan_concrete'; navy='blue_concrete'; amber='yellow_concrete'; orange='orange_concrete'
    green='lime_concrete'; red='red_concrete'; violet='purple_concrete'; glass='glass'; coal='coal_block'
    furnace='furnace_front'; vent='blast_furnace_side'; wood='stripped_spruce_log'; screen='cyan_terracotta'
}
$models = [ordered]@{}
function Box([double[]]$From, [double[]]$To, [string]$Texture, [hashtable]$Overrides = @{}) {
    $faces = [ordered]@{}
    foreach ($face in @('north','east','south','west','up','down')) {
        $key = if ($Overrides.ContainsKey($face)) { $Overrides[$face] } else { $Texture }
        $faces[$face] = @{ texture = "#$key" }
    }
    $script:parts.Add([ordered]@{from=$From;to=$To;faces=$faces})
}
function Start-Model { $script:parts = [System.Collections.Generic.List[object]]::new() }
function Base { Box @(0,0,0) @(16,2,16) 'dark'; Box @(1,2,1) @(15,3,15) 'steel' }
function Front([int]$Height=5) {
    # Cyan front/output, copper rear/input: orientation cues, never a live status indicator.
    Box @(5,$Height,0) @(11,($Height+2),1) 'blue'
    Box @(5,$Height,15) @(11,($Height+2),16) 'copper'
}
function Screen([int]$Height=7) {
    Box @(3,$Height,0.5) @(9,($Height+4),1.5) 'black'
    Box @(3.5,($Height+0.5),0.25) @(8.5,($Height+3.5),0.5) 'screen'
    Box @(11,$Height,0.5) @(13,($Height+2),1.5) 'amber'
}
function Machine-Body([int]$Height=12, [string]$Color='body') {
    Base; Box @(1,3,1) @(15,$Height,15) $Color
    Box @(1,($Height-1),1) @(15,$Height,15) 'dark'
}
function Tank([int]$X,[int]$Z,[int]$Width,[int]$Height,[string]$Color='steel') {
    # Two overlapping rectangular prisms form a chamfered eight-sided vessel.
    Box @(($X+1),3,$Z) @(($X+$Width-1),$Height,($Z+$Width)) $Color
    Box @($X,3,($Z+1)) @(($X+$Width),$Height,($Z+$Width-1)) $Color
    Box @(($X+1),($Height-1),($Z+1)) @(($X+$Width-1),($Height+1),($Z+$Width-1)) 'dark'
}
function Save-Model([string]$Name) {
    if ($models.Contains($Name)) { throw "Repeated model: $Name" }
    # Keep decorative overlays slightly proud of earlier surfaces, avoiding depth fighting.
    # The whole assembly is first inset 0.025 model units; each later part grows by <0.021.
    # This retains the original outline envelope (including 4-high belts and 12-high arms).
    $lower = @(0.0,0.0,0.0); $upper = @(16.0,16.0,16.0)
    if ($Name -in @('transport_belt','fast_belt','express_belt','splitter','underground_belt')) { $upper[1]=4.0 }
    if ($Name.Contains('inserter')) { $lower[0]=4.0;$upper[0]=12.0;$upper[1]=12.0 }
    if ($Name -eq 'power_pole') { $lower[0]=2.0;$upper[0]=14.0;$lower[2]=5.0;$upper[2]=11.0 }
    $partIndex=0
    foreach ($part in $script:parts) {
        $offset=(++$partIndex)*0.001
        for ($axis=0; $axis -lt 3; $axis++) {
            $extent=$upper[$axis]-$lower[$axis];$scale=($extent-0.05)/$extent
            $part.from[$axis]=[math]::Round($lower[$axis]+0.025+($part.from[$axis]-$lower[$axis])*$scale-$offset,6)
            $part.to[$axis]=[math]::Round($lower[$axis]+0.025+($part.to[$axis]-$lower[$axis])*$scale+$offset,6)
        }
    }
    $used = [ordered]@{particle='minecraft:block/gray_concrete'}
    foreach ($part in $script:parts) { foreach ($face in $part.faces.Values) {
        $key = $face.texture.Substring(1)
        if (-not $palette.Contains($key)) { throw "Unknown palette key: $key" }
        $used[$key] = "minecraft:block/$($palette[$key])"
    }}
    $models[$Name] = [ordered]@{parent='minecraft:block/block';ambientocclusion=$true;textures=$used;elements=@($script:parts.ToArray())}
}

# Transport remains inside the existing low collision/outline envelopes.
foreach ($name in @('transport_belt','fast_belt','express_belt','splitter','underground_belt')) {
    Start-Model
    $edge = switch ($name) { 'fast_belt' {'red'} 'express_belt' {'blue'} default {'amber'} }
    Box @(0,0,0) @(16,2,16) 'dark'
    Box @(0,2,0) @(2,4,16) $edge; Box @(14,2,0) @(16,4,16) $edge
    Box @(2,2,0) @(7.75,3.8,16) 'black'; Box @(8.25,2,0) @(14,3.8,16) 'black'
    Box @(7.75,2,0) @(8.25,4,16) 'steel'
    foreach ($x in @(5,11)) {
        Box @(($x-0.5),3.8,5) @(($x+0.5),4,11) 'white'
        Box @(($x-1.5),3.8,4) @(($x+1.5),4,5) 'white'
        Box @(($x-0.5),3.8,3) @(($x+0.5),4,4) 'white'
    }
    if ($name -eq 'underground_belt') { Box @(2,2,13) @(14,4,16) 'steel'; Box @(3,3.8,13) @(13,4,14) 'orange' }
    if ($name -eq 'splitter') { Box @(0,3.8,6) @(16,4,7) 'orange'; Box @(0,3.8,9) @(16,4,10) 'orange' }
    Save-Model $name
}
foreach ($name in @('inserter','fast_inserter','filter_inserter','burner_inserter','long_inserter','stack_inserter')) {
    Start-Model
    $arm = switch ($name) {'fast_inserter' {'blue'} 'filter_inserter' {'violet'} 'burner_inserter' {'dark'} 'long_inserter' {'red'} 'stack_inserter' {'green'} default {'amber'}}
    Box @(4,0,4) @(12,3,12) 'dark'; Box @(5,3,5) @(11,5,11) $arm
    Box @(6,5,6) @(10,10,10) 'steel'; Box @(5,9,3) @(11,12,11) $arm
    Box @(6,9,0) @(10,11,16) 'steel'; Box @(4,7,0) @(6,10,3) $arm; Box @(10,7,0) @(12,10,3) $arm
    Box @(6,6,13) @(10,9,16) 'copper'
    if ($name -eq 'stack_inserter') { Box @(4,6,0) @(12,7,1) 'green' }
    Save-Model $name
}
foreach ($name in @('pipe','heat_pipe','signal_wire','underground_pipe')) {
    Start-Model
    if ($name -eq 'signal_wire') {
        Box @(0,1,6) @(16,3,8) 'red'; Box @(0,1,8) @(16,3,10) 'green'
        Box @(6,1,0) @(8,3,16) 'red'; Box @(8,1,0) @(10,3,16) 'green'
        Box @(6,0,6) @(10,5,10) 'dark'
    } elseif ($name -eq 'underground_pipe') {
        Base; Box @(5,3,5) @(11,12,11) 'steel'; Box @(5,6,0) @(11,12,8) 'steel'
        Box @(4,5,0) @(12,13,2) 'copper'; Box @(4,3,4) @(12,5,12) 'amber'
    } else {
        $metal = if ($name -eq 'heat_pipe') {'copper'} else {'steel'}
        Box @(6,6,0) @(10,10,16) $metal; Box @(0,6,6) @(16,10,10) $metal; Box @(6,0,6) @(10,16,10) $metal
        Box @(5,5,0) @(11,11,2) 'dark'; Box @(5,5,14) @(11,11,16) 'dark'
        Box @(0,5,5) @(2,11,11) 'dark'; Box @(14,5,5) @(16,11,11) 'dark'
        Box @(5,0,5) @(11,2,11) 'dark'; Box @(5,14,5) @(11,16,11) 'dark'
    }
    Save-Model $name
}
Start-Model
Box @(5,0,5) @(11,3,11) 'dark'; Box @(7,3,7) @(9,16,9) 'steel'; Box @(2,12,6) @(14,14,10) 'copper'
foreach ($x in @(3,11)) { Box @($x,10,6) @(($x+2),16,10) 'white'; Box @(($x-0.5),13,5) @(($x+2.5),14,11) 'dark' }
Save-Model 'power_pole'

# Open drill frames expose the shaft and stepped cutting head.
foreach ($name in @('burner_drill','electric_drill','quarry')) {
    Start-Model
    $trim = if ($name -eq 'burner_drill') {'copper'} elseif ($name -eq 'quarry') {'amber'} else {'blue'}
    Box @(0,0,0) @(3,2,16) 'dark'; Box @(13,0,0) @(16,2,16) 'dark'; Box @(3,0,13) @(13,2,16) 'dark'
    Box @(1,2,10) @(4,14,13) 'steel'; Box @(12,2,10) @(15,14,13) 'steel'; Box @(1,13,3) @(15,16,13) $trim
    Box @(5,9,4) @(11,14,10) 'dark'; Box @(7,3,6) @(9,10,8) 'steel'
    Box @(4,2,3) @(12,4,11) 'copper'; Box @(5,1,4) @(11,2,10) 'steel'; Box @(6,0,5) @(10,1,9) 'dark'
    Box @(5,6,13) @(11,11,16) 'vent'; Box @(4,2,0) @(12,4,2) $trim
    if ($name -eq 'quarry') { Box @(0,0,0) @(16,2,2) 'amber'; Box @(1,2,1) @(3,13,3) 'steel'; Box @(13,2,1) @(15,13,3) 'steel' }
    Save-Model $name
}
foreach ($name in @('factory_furnace','factory_generator','boiler')) {
    Start-Model; Machine-Body 12
    Box @(3,3,0) @(13,10,1) 'dark' @{north='furnace'}
    Box @(2,12,3) @(14,14,13) 'steel'; Box @(10,14,10) @(14,16,14) 'dark'
    Box @(0,5,4) @(1,10,12) 'vent'; Box @(15,5,4) @(16,10,12) 'vent'
    if ($name -eq 'factory_generator') {
        Box @(3,14,5) @(9,16,11) 'copper'; Box @(6,6,15) @(10,10,16) 'amber'
    } elseif ($name -eq 'boiler') {
        Box @(5,8,15) @(11,12,16) 'blue'; Box @(0,12,5) @(2,16,11) 'copper'
    } else { Box @(5,11,0) @(11,12,1) 'blue' }
    Save-Model $name
}
foreach ($name in @('assembler','assembler_2','assembler_3','blueprint_builder')) {
    Start-Model; Base
    $trim = switch ($name) {'assembler_2' {'copper'} 'assembler_3' {'green'} 'blueprint_builder' {'navy'} default {'amber'}}
    Box @(2,3,2) @(14,6,14) 'body'; Box @(3,6,3) @(13,7,13) 'dark'
    Box @(1,3,10) @(4,14,14) 'steel'; Box @(12,3,10) @(15,14,14) 'steel'; Box @(1,13,3) @(15,16,14) $trim
    Box @(6,9,5) @(10,13,9) 'dark'; Box @(5,8,4) @(11,10,10) 'steel'
    Box @(3,6,4) @(5,8,11) 'copper'; Box @(11,6,4) @(13,8,11) 'copper'; Front 3
    if ($name -eq 'assembler_2') { Box @(3,14,2) @(5,16,3) 'white'; Box @(7,14,2) @(9,16,3) 'white' }
    if ($name -eq 'assembler_3') { foreach ($x in @(3,7,11)) { Box @($x,14,2) @(($x+2),16,3) 'white' } }
    if ($name -eq 'blueprint_builder') { Box @(4,7,3) @(12,7.2,11) 'navy'; Box @(7,7.2,3) @(8,7.4,11) 'white'; Box @(4,7.2,6) @(12,7.4,7) 'white' }
    Save-Model $name
}
foreach ($name in @('fluid_tank','accumulator','nuclear_reactor','centrifuge')) {
    Start-Model; Base
    $metal = if ($name -eq 'nuclear_reactor') {'white'} else {'steel'}
    Tank 2 2 12 14 $metal
    Box @(1,4,5) @(2,13,11) 'dark'; Box @(14,4,5) @(15,13,11) 'dark'
    if ($name -eq 'fluid_tank') {
        Box @(7,4,1) @(9,12,2) 'blue'; Box @(6,14,6) @(10,16,10) 'copper'; Front 4
    } elseif ($name -eq 'accumulator') {
        Box @(4,15,5) @(6,16,11) 'copper'; Box @(10,15,5) @(12,16,11) 'copper'
        Box @(3,5,1) @(5,12,2) 'amber'; Box @(11,5,1) @(13,12,2) 'amber'; Box @(7,8,0.5) @(9,10,1.5) 'black'
    } elseif ($name -eq 'nuclear_reactor') {
        Box @(3,6,1) @(13,8,2) 'amber'; Box @(7,4,0.5) @(9,10,1.5) 'black'
        Box @(0,9,6) @(2,12,10) 'copper'; Box @(14,9,6) @(16,12,10) 'copper'; Box @(6,14,6) @(10,16,10) 'dark'
    } else {
        Box @(5,14,5) @(11,16,11) 'dark'; Box @(7,14,3) @(9,16,13) 'green'; Front 5
    }
    Save-Model $name
}
foreach ($name in @('fluid_pump','offshore_pump','fluid_filler','fluid_emptier')) {
    Start-Model; Base
    Box @(4,4,4) @(12,11,12) 'steel'; Box @(5,3,5) @(11,12,11) 'steel'
    Box @(5,6,0) @(11,10,5) 'blue'; Box @(5,6,12) @(11,10,16) 'copper'
    Box @(3,10,5) @(13,13,11) 'dark'; Box @(7,13,6) @(9,15,10) 'copper'
    if ($name -eq 'offshore_pump') { Box @(5,0,12) @(11,7,16) 'blue'; Box @(4,0,11) @(12,2,16) 'dark' }
    if ($name -in @('fluid_filler','fluid_emptier')) {
        Box @(1,3,3) @(4,14,6) 'steel'; Box @(1,13,2) @(8,15,6) 'steel'
        Box @(6,10,2) @(8,13,4) 'copper'; Box @(5,3,1) @(9,7,5) $(if ($name -eq 'fluid_filler') {'blue'} else {'orange'})
    }
    Save-Model $name
}
foreach ($name in @('chemical_plant','oil_refinery','heat_exchanger')) {
    Start-Model; Base
    $tankColor = if ($name -eq 'oil_refinery') {'dark'} elseif ($name -eq 'heat_exchanger') {'copper'} else {'steel'}
    Tank 1 7 6 14 $tankColor; Tank 9 7 6 12 $tankColor
    Box @(5,9,8) @(11,11,10) 'copper'; Box @(2,3,2) @(14,7,6) 'body'
    Box @(3,7,2) @(6,9,5) 'navy'; Box @(10,7,2) @(13,10,5) 'copper'; Front 4
    if ($name -eq 'oil_refinery') { Box @(2,8,6) @(6,9,7) 'amber'; Box @(10,6,6) @(14,7,7) 'amber' }
    if ($name -eq 'heat_exchanger') { Box @(0,5,8) @(1,11,12) 'amber'; Box @(15,5,8) @(16,11,12) 'blue' }
    Save-Model $name
}
foreach ($name in @('steam_engine','steam_turbine')) {
    Start-Model; Base
    Box @(3,4,3) @(13,12,14) 'steel'; Box @(5,3,3) @(11,14,14) 'steel'
    Box @(2,5,7) @(14,11,10) 'copper'; Box @(5,6,0) @(11,10,3) 'dark'
    Box @(4,5,1) @(12,11,2) 'dark'; Box @(6,3,1) @(10,13,2) 'dark'
    Box @(7,7,0) @(9,9,1) 'amber'; Box @(5,6,14) @(11,10,16) 'blue'
    if ($name -eq 'steam_turbine') { foreach ($y in @(4,7,10,13)) { Box @(2,$y,2) @(14,($y+1),3) 'copper' } }
    Save-Model $name
}
Start-Model; Base
Box @(2,3,5) @(4,12,11) 'steel'; Box @(12,3,5) @(14,12,11) 'steel'; Box @(0,11,0) @(16,13,16) 'steel'
foreach ($x in @(1,8)) { foreach ($z in @(1,8)) { Box @($x,13,$z) @(($x+6),13.5,($z+6)) 'navy' } }
Box @(2,3,2) @(14,5,4) 'dark'; Save-Model 'solar_panel'
foreach ($name in @('lab','beacon','equipment_charger')) {
    Start-Model; Base; Box @(2,3,2) @(14,6,14) 'white'
    if ($name -eq 'lab') {
        foreach ($column in @(@(4,5,'red'),@(7,9,'green'),@(10,6,'navy'))) {
            $x=[int]$column[0]; $z=[int]$column[1]; Box @($x,6,$z) @(($x+2),10,($z+2)) ([string]$column[2]); Box @($x,10,$z) @(($x+2),11,($z+2)) 'steel'
        }
        Box @(2,6,2) @(14,14,14) 'glass'; Box @(1,14,1) @(15,15,15) 'steel'; Front 3
    } elseif ($name -eq 'beacon') {
        Box @(6,6,6) @(10,12,10) 'violet'; Box @(3,6,3) @(13,14,13) 'glass'
        Box @(2,13,2) @(14,15,14) 'copper'; Box @(7,15,7) @(9,16,9) 'steel'
        foreach ($x in @(2,12)) { Box @($x,6,2) @(($x+2),13,4) 'dark' }
    } else {
        Box @(2,6,11) @(14,15,14) 'dark'; Box @(4,8,10) @(12,14,11) 'blue'
        Box @(3,6,3) @(5,10,10) 'copper'; Box @(11,6,3) @(13,10,10) 'copper'; Box @(6,6,4) @(10,7,10) 'black'; Front 3
    }
    Save-Model $name
}
foreach ($name in @('provider_chest','requester_chest','active_provider_chest','storage_chest','buffer_chest')) {
    Start-Model; Base
    $role = switch ($name) {'provider_chest' {'red'} 'requester_chest' {'blue'} 'active_provider_chest' {'violet'} 'buffer_chest' {'green'} default {'amber'}}
    Box @(1,3,1) @(15,12,15) 'wood'; Box @(1,12,1) @(15,14,15) 'dark'
    Box @(1,3,1) @(3,12,15) 'steel'; Box @(13,3,1) @(15,12,15) 'steel'
    Box @(3,7,0) @(13,10,1) $role; Box @(7,6,0) @(9,11,1) 'steel'
    Box @(3,14,6) @(13,15,10) $role; Save-Model $name
}
Start-Model; Machine-Body 9
Box @(0,9,0) @(16,11,16) 'dark'; Box @(2,11,2) @(14,12,14) 'amber'
Box @(5,12,3) @(6,12.25,13) 'white'; Box @(10,12,3) @(11,12.25,13) 'white'; Box @(6,12,7) @(10,12.25,9) 'white'
Box @(0,11,0) @(2,15,2) 'steel'; Box @(14,11,14) @(16,15,16) 'steel'; Front 4
Save-Model 'roboport'
foreach ($name in @('rail_signal','rail_chain_signal')) {
    Start-Model; Base; Box @(7,3,8) @(9,13,10) 'steel'; Box @(4,7,5) @(12,16,9) 'dark'
    Box @(6,12,4) @(10,15,5) 'red'; Box @(6,8,4) @(10,11,5) 'green'
    if ($name -eq 'rail_chain_signal') { Box @(2,9,5) @(4,14,9) 'blue'; Box @(12,9,5) @(14,14,9) 'blue' }
    Box @(3,15,3) @(13,16,9) 'steel'; Save-Model $name
}
foreach ($name in @('train_station','circuit_controller','constant_combinator','arithmetic_combinator','decider_combinator','signal_reader','statistics_monitor')) {
    Start-Model; Base
    Box @(1,3,3) @(15,8,15) 'body'; Box @(1,8,8) @(15,14,15) 'dark'
    Box @(2,8,6) @(14,13,8) 'black'; Box @(3,9,5.5) @(13,12,6) 'screen'
    Box @(3,8,3) @(5,9,5) 'copper'; Box @(7,8,3) @(9,9,5) 'amber'; Box @(11,8,3) @(13,9,5) 'white'
    switch ($name) {
        'train_station' { Box @(2,14,10) @(4,16,14) 'amber'; Box @(12,14,10) @(14,16,14) 'amber'; Box @(4,3,0) @(12,5,3) 'dark'; Box @(5,4,0) @(6,5,3) 'steel'; Box @(10,4,0) @(11,5,3) 'steel' }
        'constant_combinator' { Box @(7,9,5) @(9,12,5.5) 'red' }
        'arithmetic_combinator' { Box @(7,9,5) @(9,12,5.5) 'white'; Box @(5,10,5) @(11,11,5.5) 'white' }
        'decider_combinator' { Box @(5,9,5) @(11,10,5.5) 'violet'; Box @(5,11,5) @(11,12,5.5) 'violet' }
        'signal_reader' { Box @(5,9,5) @(11,12,5.5) 'amber'; Box @(6,10,4.5) @(10,11,5) 'black' }
        'statistics_monitor' { foreach ($bar in @(@(4,9,10),@(7,9,11),@(10,9,12))) { Box @($bar[0],$bar[1],5) @(($bar[0]+1),$bar[2],5.5) 'green' } }
        default { Box @(5,9,5) @(11,10,5.5) 'red'; Box @(5,11,5) @(11,12,5.5) 'green' }
    }
    Save-Model $name
}
foreach ($name in @('gun_turret','laser_turret','flamethrower_turret')) {
    Start-Model; Base; Box @(4,3,4) @(12,7,12) 'steel'; Box @(3,7,5) @(13,11,13) 'dark'
    if ($name -eq 'gun_turret') { Box @(6,8,0) @(10,10,8) 'steel'; Box @(5,7,0) @(11,11,2) 'dark'; Box @(2,7,7) @(4,11,12) 'copper' }
    elseif ($name -eq 'laser_turret') { Box @(5,8,1) @(11,12,8) 'white'; Box @(6,9,0) @(10,11,1) 'red'; Box @(6,11,8) @(10,14,12) 'copper' }
    else { Box @(5,8,0) @(8,10,8) 'copper'; Box @(8,8,0) @(11,10,8) 'copper'; Box @(6,11,8) @(10,15,13) 'orange'; Box @(6,6,14) @(10,10,16) 'copper' }
    Save-Model $name
}
Start-Model; Base; Box @(5,3,5) @(11,7,11) 'steel'; Box @(7,7,7) @(9,12,9) 'dark'
Box @(2,10,6) @(14,12,13) 'steel'; Box @(1,12,5) @(15,14,7) 'steel'; Box @(1,12,7) @(3,15,14) 'steel'; Box @(13,12,7) @(15,15,14) 'steel'
Box @(6,12,6) @(10,13,10) 'dark'; Box @(7,12,2) @(9,14,7) 'copper'; Save-Model 'radar'
Start-Model; Machine-Body 13; Box @(2,13,2) @(14,15,14) 'dark'
foreach ($x in @(3,6,9,12)) { Box @($x,5,0) @(($x+1),12,1) 'steel'; Box @($x,15,3) @(($x+1),16,13) 'steel' }
Box @(5,4,15) @(11,7,16) 'green'; Save-Model 'air_filter'
Start-Model; Base
Box @(1,3,1) @(4,15,15) 'dark'; Box @(12,3,1) @(15,15,15) 'dark'; Box @(4,3,1) @(12,15,4) 'dark'; Box @(4,3,12) @(12,15,15) 'dark'
Box @(4,3,4) @(12,5,12) 'black'; Box @(6,5,6) @(10,12,10) 'white'; Box @(7,12,7) @(9,15,9) 'red'
Box @(1,15,1) @(15,16,3) 'amber'; Box @(1,15,13) @(15,16,15) 'amber'; Box @(1,15,3) @(3,16,13) 'steel'; Box @(13,15,3) @(15,16,13) 'steel'
Front 5; Save-Model 'rocket_silo'

# Materials processors: distinct original silhouettes, using the same bounded geometry budget.
foreach ($name in @('ore_crusher','ore_washer','thermal_separator','compressor','extractor','metal_former','recycler','alloy_furnace')) {
    Start-Model; Base
    switch ($name) {
        'ore_crusher' {
            Box @(1,3,2) @(15,9,14) 'body'; Box @(2,9,3) @(14,10,13) 'dark'
            Box @(2,10,3) @(5,16,13) 'steel'; Box @(11,10,3) @(14,16,13) 'steel'
            Box @(5,10,4) @(7,14,12) 'coal'; Box @(9,10,4) @(11,14,12) 'coal'; Front 5
        }
        'ore_washer' {
            Tank 2 3 12 13 'blue'; Box @(4,13,5) @(12,15,11) 'steel'
            Box @(13,4,0) @(15,10,8) 'copper'; Box @(3,4,0) @(11,7,1) 'glass'; Front 8
        }
        'thermal_separator' {
            Tank 3 3 10 15 'orange'; Box @(1,3,1) @(3,11,4) 'steel'
            Box @(13,3,12) @(15,11,15) 'steel'; Box @(5,4,0) @(11,7,2) 'dark'; Front 8
        }
        'compressor' {
            Box @(2,3,3) @(5,15,13) 'steel'; Box @(11,3,3) @(14,15,13) 'steel'
            Box @(2,14,3) @(14,16,13) 'navy'; Box @(7,8,6) @(9,14,10) 'copper'
            Box @(5,7,4) @(11,9,12) 'steel'; Box @(5,3,4) @(11,5,12) 'dark'; Front 4
        }
        'extractor' {
            Tank 2 3 7 14 'green'; Box @(10,3,4) @(15,10,13) 'body'
            Box @(8,7,5) @(12,9,7) 'copper'; Box @(10,5,1) @(14,8,4) 'glass'; Front 10
        }
        'metal_former' {
            Box @(1,3,3) @(4,14,14) 'navy'; Box @(12,3,3) @(15,14,14) 'navy'
            Box @(4,5,6) @(12,8,10) 'steel'; Box @(4,10,6) @(12,13,10) 'steel'
            Box @(4,8,1) @(12,9,15) 'copper'; Front 4
        }
        'recycler' {
            Box @(1,3,2) @(15,12,14) 'green'; Box @(2,12,3) @(14,14,13) 'dark'
            Box @(3,14,4) @(13,15,12) 'black'; Box @(3,5,0) @(13,8,2) 'steel'; Front 9
        }
        'alloy_furnace' {
            Box @(1,3,1) @(15,14,15) 'body'; Box @(2,5,0) @(7,10,1) 'furnace'
            Box @(9,5,0) @(14,10,1) 'furnace'; Box @(4,14,4) @(7,16,7) 'dark'
            Box @(9,14,9) @(12,16,12) 'dark'; Front 11
        }
    }
    Save-Model $name
}

# Fixed six-axis cable terminals: the network, not the model, decides which neighbors conduct.
# These are ordinary cached baked models; no connection renderer or per-block tick is added.
foreach ($name in @('mv_cable','hv_cable')) {
    Start-Model
    $high = $name -eq 'hv_cable'; $color = if ($high) { 'violet' } else { 'blue' }
    $edge = if ($high) { 5.5 } else { 6.0 }; $opposite = 16 - $edge
    Box @(0,$edge,$edge) @(16,$opposite,$opposite) $color
    Box @($edge,0,$edge) @($opposite,16,$opposite) $color
    Box @($edge,$edge,0) @($opposite,$opposite,16) $color
    Box @(5,5,5) @(11,11,11) 'dark'
    Box @(0,($edge-0.5),($edge-0.5)) @(1,($opposite+0.5),($opposite+0.5)) 'steel'
    Box @(15,($edge-0.5),($edge-0.5)) @(16,($opposite+0.5),($opposite+0.5)) 'steel'
    Box @(($edge-0.5),0,($edge-0.5)) @(($opposite+0.5),1,($opposite+0.5)) 'steel'
    Box @(($edge-0.5),15,($edge-0.5)) @(($opposite+0.5),16,($opposite+0.5)) 'steel'
    Box @(($edge-0.5),($edge-0.5),0) @(($opposite+0.5),($opposite+0.5),1) 'steel'
    Box @(($edge-0.5),($edge-0.5),15) @(($opposite+0.5),($opposite+0.5),16) 'steel'
    if ($high) { Box @(5,11,5) @(11,11.5,11) 'amber' }
    Save-Model $name
}

# Rear input (+Z), front output (-Z). Green/cyan/violet indicate LV/MV/HV.
# A white arrow on top points toward the output; it never represents a live power status.
foreach ($name in @('lv_mv_transformer','mv_lv_transformer','mv_hv_transformer','hv_mv_transformer')) {
    Start-Model
    $tiers = $name.Split('_')
    $tierColor = @{lv='green';mv='blue';hv='violet'}
    $inputColor = $tierColor[$tiers[0]]; $outputColor = $tierColor[$tiers[1]]
    $high = $name.Contains('hv'); $height = if ($high) { 11 } else { 10 }
    Base
    Box @(2,3,2) @(14,$height,14) $(if ($high) { 'dark' } else { 'body' })
    Box @(3,$height,5) @(6,14,12) 'copper'
    Box @(10,$height,5) @(13,14,12) 'copper'
    Box @(3,14,5) @(6,15,12) $inputColor
    Box @(10,14,5) @(13,15,12) $outputColor
    Box @(5,4,0) @(11,9,2) 'black'
    Box @(6,5,0) @(10,8,0.5) $outputColor
    Box @(5,4,14) @(11,9,16) 'black'
    Box @(6,5,15.5) @(10,8,16) $inputColor
    Box @(7.5,$height,3) @(8.5,($height+0.5),7) 'white'
    Box @(6.5,$height,2) @(9.5,($height+0.5),3) 'white'
    Box @(7.5,$height,1) @(8.5,($height+0.5),2) 'white'
    if ($high) { Box @(1.5,5,6) @(2,8,10) 'amber' }
    Save-Model $name
}

# Handheld items use the same palette helpers but do not change any block geometry.
# Uses the existing Start-Model, Box and palette helpers; never changes block models.
$toolModels = [ordered]@{}
function Save-ToolModel([string]$Name) {
    $used = [ordered]@{particle='minecraft:block/gray_concrete'}
    foreach ($part in $script:parts) { foreach ($face in $part.faces.Values) {
        $key = $face.texture.Substring(1)
        if (-not $palette.Contains($key)) { throw "Unknown tool palette key: $key" }
        $used[$key] = "minecraft:block/$($palette[$key])"
    }}
    $display = [ordered]@{
        gui = [ordered]@{rotation=@(25,135,-10);translation=@(0,0,0);scale=@(0.9,0.9,0.9)}
        ground = [ordered]@{rotation=@(0,0,0);translation=@(0,3,0);scale=@(0.45,0.45,0.45)}
        fixed = [ordered]@{rotation=@(0,90,0);translation=@(0,0,0);scale=@(0.85,0.85,0.85)}
        firstperson_righthand = [ordered]@{rotation=@(0,-90,20);translation=@(1.2,2,-1.5);scale=@(0.6,0.6,0.6)}
        firstperson_lefthand = [ordered]@{rotation=@(0,90,-20);translation=@(1.2,2,-1.5);scale=@(0.6,0.6,0.6)}
        thirdperson_righthand = [ordered]@{rotation=@(0,-90,0);translation=@(0,2,1);scale=@(0.6,0.6,0.6)}
        thirdperson_lefthand = [ordered]@{rotation=@(0,90,0);translation=@(0,2,1);scale=@(0.6,0.6,0.6)}
    }
    $toolModels[$Name] = [ordered]@{
        parent='minecraft:block/block';gui_light='front';ambientocclusion=$false
        textures=$used;elements=@($script:parts.ToArray());display=$display
    }
}

# A cyan pistol drill: battery, insulated grip, motor, copper collar and stepped steel bit.
# The bit points north (-Z); no rotation animation or block entity renderer is required.
Start-Model
Box @(5,0.5,8) @(11,2.5,14) 'navy'
Box @(6,2.5,10) @(10,8.5,13) 'black'
Box @(4.5,8,7) @(11.5,13,13) 'blue'
Box @(5,8.5,13) @(11,12.5,14) 'dark'
Box @(6,13,8) @(10,13.6,12) 'steel'
Box @(5.5,8.5,6) @(10.5,12.5,7) 'copper'
Box @(6,9,4.5) @(10,12,6) 'dark'
Box @(6.8,9.8,2) @(9.2,11.2,4.5) 'steel'
Box @(6.6,9.6,2.4) @(9.4,11.4,2.8) 'dark'
Box @(6.6,9.6,3.7) @(9.4,11.4,4.1) 'dark'
Box @(7.3,10.1,0.5) @(8.7,10.9,2) 'steel'
Box @(6.8,6.6,8.8) @(9.2,8,10) 'amber'
Save-ToolModel 'powered_drill'

# An orange chainsaw: broad motor and battery, upper/rear grips and a slim toothed guide bar.
Start-Model
Box @(4.5,5,8.5) @(11.5,10,14) 'orange'
Box @(4.2,6,10) @(4.5,9,13) 'dark'
Box @(5,2,11) @(11,5,15) 'black'
Box @(6,10,13) @(10,14,15) 'black'
Box @(6,12,9) @(10,14,13) 'black'
Box @(3,9,9) @(4.5,13,11) 'black'
Box @(3,13,9) @(12.5,14.2,11) 'steel'
Box @(7,7,0.5) @(9,11.5,10) 'coal'
Box @(6.9,7.8,1.5) @(9.1,10.7,9.5) 'steel'
Box @(6.8,6.6,2) @(9.2,7,3) 'steel'
Box @(6.8,6.6,5) @(9.2,7,6) 'steel'
Box @(6.8,11.5,4) @(9.2,11.9,5) 'steel'
Save-ToolModel 'powered_chainsaw'

# Build the authoritative name set without changing Java or content metadata.
$baseNodes = @('burner_drill','electric_drill','quarry','transport_belt','fast_belt','express_belt','splitter','underground_belt','inserter','fast_inserter','filter_inserter','factory_furnace','assembler','chemical_plant','centrifuge','lab','pipe','fluid_tank','fluid_pump','offshore_pump','boiler','steam_engine','solar_panel','accumulator','nuclear_reactor','oil_refinery','factory_generator','power_pole','provider_chest','requester_chest','roboport','train_station','circuit_controller','blueprint_builder')
$manifest = Get-Content -LiteralPath (Join-Path $modelProject 'content/factory-expansion.json') -Raw -Encoding UTF8 | ConvertFrom-Json
$expected = @($baseNodes) + @($manifest.nodes | ForEach-Object {$_.id})
try {
    if (@($models.Keys).Count -ne $expected.Count) { throw "Model count mismatch: $($models.Count), expected $($expected.Count)" }
    foreach ($name in $expected) {
        if (-not $models.Contains($name)) { throw "Missing custom model: $name" }
        $model = $models[$name]
        if ($model.elements.Count -lt 2 -or $model.elements.Count -gt 20) { throw "Model must contain 2..20 cuboids: $name ($($model.elements.Count))" }
        foreach ($texture in $model.textures.Values) {
            $path = 'assets/minecraft/textures/' + $texture.Substring('minecraft:'.Length) + '.png'
            if ($null -eq $modelVanilla.GetEntry($path)) { throw "Unknown cached vanilla texture: $texture" }
        }
        foreach ($part in $model.elements) { for ($axis=0; $axis -lt 3; $axis++) {
            if ($part.from[$axis] -lt 0 -or $part.to[$axis] -gt 16 -or $part.from[$axis] -ge $part.to[$axis]) { throw "Invalid geometry: $name" }
        }}
    }
# Insert inside the existing validation try, after the block-model loop and before finally.
foreach ($name in $toolModels.Keys) {
    if ($name -notin @($manifest.items | ForEach-Object {$_.id})) { throw "Unregistered tool model: $name" }
    $model = $toolModels[$name]
    if ($model.elements.Count -lt 2 -or $model.elements.Count -gt 12) { throw "Tool must contain 2..12 cuboids: $name" }
    foreach ($texture in $model.textures.Values) {
        $path = 'assets/minecraft/textures/' + $texture.Substring('minecraft:'.Length) + '.png'
        if ($null -eq $modelVanilla.GetEntry($path)) { throw "Unknown cached tool texture: $texture" }
    }
    foreach ($part in $model.elements) { for ($axis=0; $axis -lt 3; $axis++) {
        if ($part.from[$axis] -lt 0 -or $part.to[$axis] -gt 16 -or $part.from[$axis] -ge $part.to[$axis]) { throw "Invalid tool geometry: $name" }
    }}
}

} finally { $modelVanilla.Dispose() }

function Write-ModelJson([string]$Relative, $Data) {
    $destination = Join-Path $modelAssets $Relative
    $json = ($Data | ConvertTo-Json -Depth 24 -Compress) + [Environment]::NewLine
    if ($CheckOnly) {
        if (-not (Test-Path -LiteralPath $destination)) { throw "Missing generated asset: $Relative" }
        $actual = Get-Content -LiteralPath $destination -Raw -Encoding UTF8 | ConvertFrom-Json | ConvertTo-Json -Depth 24 -Compress
        if ($actual -cne $json.Trim()) { throw "Generated asset is stale: $Relative" }
    } else { [System.IO.File]::WriteAllText($destination, $json, $modelUtf8) }
}
foreach ($name in $models.Keys) {
    Write-ModelJson "models/block/$name.json" $models[$name]
    Write-ModelJson "models/item/$name.json" ([ordered]@{parent="genesis:block/$name"})
    $variants = [ordered]@{}; $rotation=0
    foreach ($facing in @('north','east','south','west')) { $variants["facing=$facing"]=[ordered]@{model="genesis:block/$name";y=$rotation}; $rotation+=90 }
    Write-ModelJson "blockstates/$name.json" ([ordered]@{variants=$variants})
}
# Insert after the existing block-model write loop and before if ($Preview).
foreach ($name in $toolModels.Keys) { Write-ModelJson "models/item/$name.json" $toolModels[$name] }
Write-Output "Electric tool geometry: $($toolModels.Count) own item models; maximum 12 cuboids; no animated renderer."

if ($Preview) {
    # Engineering contact sheet: solid palette, not a screenshot or a claim of native visual validation.
    Add-Type -AssemblyName System.Drawing
    Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
namespace Genesis.Tools {
    public sealed class GeometryPreview {
        readonly int width, height;
        readonly int[] colors;
        readonly float[] depths;
        public GeometryPreview(int width, int height, int background) {
            this.width=width; this.height=height;
            colors=new int[width*height]; depths=new float[width*height];
            for (int i=0;i<colors.Length;i++) { colors[i]=background; depths[i]=float.NegativeInfinity; }
        }
        public void Quad(PointF[] p, float[] depth, int color) {
            Triangle(p[0],p[1],p[2],depth[0],depth[1],depth[2],color);
            Triangle(p[0],p[2],p[3],depth[0],depth[2],depth[3],color);
        }
        void Triangle(PointF a,PointF b,PointF c,float za,float zb,float zc,int color) {
            float denominator=(b.Y-c.Y)*(a.X-c.X)+(c.X-b.X)*(a.Y-c.Y);
            if (Math.Abs(denominator)<0.00001f) return;
            int minX=Math.Max(0,(int)Math.Floor(Math.Min(a.X,Math.Min(b.X,c.X))));
            int maxX=Math.Min(width-1,(int)Math.Ceiling(Math.Max(a.X,Math.Max(b.X,c.X))));
            int minY=Math.Max(0,(int)Math.Floor(Math.Min(a.Y,Math.Min(b.Y,c.Y))));
            int maxY=Math.Min(height-1,(int)Math.Ceiling(Math.Max(a.Y,Math.Max(b.Y,c.Y))));
            for (int y=minY;y<=maxY;y++) for (int x=minX;x<=maxX;x++) {
                float u=((b.Y-c.Y)*(x+0.5f-c.X)+(c.X-b.X)*(y+0.5f-c.Y))/denominator;
                float v=((c.Y-a.Y)*(x+0.5f-c.X)+(a.X-c.X)*(y+0.5f-c.Y))/denominator;
                float w=1-u-v;
                if (u < -0.00001f || v < -0.00001f || w < -0.00001f) continue;
                float z=u*za+v*zb+w*zc; int pixel=y*width+x;
                if (z>=depths[pixel]) { depths[pixel]=z; colors[pixel]=color; }
            }
        }
        public Bitmap ToBitmap() {
            var bitmap=new Bitmap(width,height,PixelFormat.Format32bppArgb);
            var data=bitmap.LockBits(new Rectangle(0,0,width,height),ImageLockMode.WriteOnly,PixelFormat.Format32bppArgb);
            try { Marshal.Copy(colors,0,data.Scan0,colors.Length); } finally { bitmap.UnlockBits(data); }
            return bitmap;
        }
    }
}
'@
    $colors = @{dark='#536069';black='#20282e';steel='#b3c2ca';body='#929fa6';copper='#bb785b';white='#e8eff0';blue='#27a3b6';navy='#375b97';amber='#e7b948';orange='#da8d48';green='#8eaf4a';red='#b45655';violet='#8d72a4';glass='#a8d1d8';coal='#242b32';furnace='#3c454c';vent='#697882';wood='#8e7461';screen='#61acb4'}
    $previewHeight = 100 + [int][math]::Ceiling($models.Count / 8.0) * 208
    $raster = New-Object Genesis.Tools.GeometryPreview 1600,$previewHeight,([System.Drawing.ColorTranslator]::FromHtml('#172129').ToArgb())
    $font = New-Object System.Drawing.Font 'Segoe UI',9
    $heading = New-Object System.Drawing.Font 'Segoe UI',18
    $whiteBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.ColorTranslator]::FromHtml('#dce8ee'))
    $labels=[System.Collections.Generic.List[object]]::new()
    $cell=0
    foreach ($name in $models.Keys) {
        $offsetX = 100 + ($cell % 8)*200; $offsetY=185+[math]::Floor($cell/8)*208
        $polygons = [System.Collections.Generic.List[object]]::new()
        foreach ($part in $models[$name].elements) {
            $a=$part.from; $b=$part.to
            $sides=@{
                north=@(@($a[0],$a[1],$a[2]),@($b[0],$a[1],$a[2]),@($b[0],$b[1],$a[2]),@($a[0],$b[1],$a[2]))
                east=@(@($b[0],$a[1],$a[2]),@($b[0],$a[1],$b[2]),@($b[0],$b[1],$b[2]),@($b[0],$b[1],$a[2]))
                up=@(@($a[0],$b[1],$a[2]),@($b[0],$b[1],$a[2]),@($b[0],$b[1],$b[2]),@($a[0],$b[1],$b[2]))
            }
            foreach ($side in @('north','east','up')) {
                if ($part.faces[$side].texture -eq '#glass') { continue }
                $points=[System.Drawing.PointF[]]@($sides[$side] | ForEach-Object { [System.Drawing.PointF]::new([single]($offsetX+($_[0]+$_[2]-16)*4.8),[single]($offsetY+($_[0]-$_[2])*2.4-$_[1]*4.8)) })
                $depths=[float[]]@($sides[$side] | ForEach-Object { $_[0]-$_[2]+$_[1] })
                $polygons.Add(@{points=$points;depths=$depths;color=$colors[$part.faces[$side].texture.Substring(1)];side=$side})
            }
        }
        foreach ($polygon in $polygons) {
            $color=[System.Drawing.ColorTranslator]::FromHtml($polygon.color); $shade=switch($polygon.side){'up'{1.0}'east'{0.74}default{0.88}}
            $shaded=[System.Drawing.Color]::FromArgb([int]($color.R*$shade),[int]($color.G*$shade),[int]($color.B*$shade))
            $raster.Quad($polygon.points,$polygon.depths,$shaded.ToArgb())
        }
        $labels.Add(@{name=$name;x=[single]($offsetX-85);y=[single]($offsetY+46)});$cell++
    }
    $canvas=$raster.ToBitmap();$graphics=[System.Drawing.Graphics]::FromImage($canvas)
    $graphics.DrawString("GENESIS / $($models.Count) DEVICE SILHOUETTES",$heading,$whiteBrush,24,14)
    $graphics.DrawString('Own geometry / static palette preview / north-facing / not a Minecraft screenshot',$font,$whiteBrush,25,47)
    foreach ($label in $labels) { $graphics.DrawString($label.name,$font,$whiteBrush,$label.x,$label.y) }
    $previewPath=Join-Path $modelProject 'reports/factory-models-contact-sheet.png'
    [System.IO.Directory]::CreateDirectory((Split-Path -Parent $previewPath)) | Out-Null
    $canvas.Save($previewPath,[System.Drawing.Imaging.ImageFormat]::Png)
    $graphics.Dispose();$canvas.Dispose();$font.Dispose();$heading.Dispose();$whiteBrush.Dispose()
    Write-Output "Geometry preview: $previewPath"
}
$total=($models.Values | ForEach-Object {$_.elements.Count} | Measure-Object -Sum).Sum
$maximum=($models.Values | ForEach-Object {$_.elements.Count} | Measure-Object -Maximum).Maximum
Write-Output "Factory geometry: $($models.Count) models, $total cuboids total, maximum $maximum; cached vanilla textures verified. CheckOnly=$CheckOnly"
