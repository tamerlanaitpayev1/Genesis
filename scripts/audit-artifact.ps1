<#
.SYNOPSIS
Checks a built Genesis production JAR without running Minecraft or downloading anything.
.EXAMPLE
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\audit-artifact.ps1
.EXAMPLE
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\audit-artifact.ps1 -ExpectedSha256 <sha256> -ReportPath reports\genesis-belts-artifact.json
.NOTES
Supports Windows PowerShell 5.1 and PowerShell 7; uses the already cached Minecraft client JAR.
Reports are create-only: existing historical reports are never overwritten.
This is a static packaging/resource audit, not a build or gameplay test.
#>
[CmdletBinding()]
param(
 [string]$JarPath = 'minecraft-mod/build/libs/genesis-0.1.0-alpha.1.jar',
 [string]$VanillaClientJar = '',
 [string]$ReportPath = '',
 [string]$ExpectedSha256 = '',
 [datetime]$NotBeforeUtc = [datetime]::MinValue
)
$ErrorActionPreference='Stop'
$taskProjectRoot = Split-Path -Parent $PSScriptRoot
if (-not [System.IO.Path]::IsPathRooted($JarPath)) { $JarPath = Join-Path $taskProjectRoot $JarPath }
if ([string]::IsNullOrWhiteSpace($VanillaClientJar)) {
 $taskGradleUser = if ([string]::IsNullOrWhiteSpace($env:GRADLE_USER_HOME)) { Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle' } else { $env:GRADLE_USER_HOME }
 $VanillaClientJar = Join-Path $taskGradleUser 'caches/fabric-loom/1.21.1/minecraft-client.jar'
}
if (-not [System.IO.Path]::IsPathRooted($VanillaClientJar)) { $VanillaClientJar = Join-Path $taskProjectRoot $VanillaClientJar }
if (-not (Test-Path -LiteralPath $VanillaClientJar -PathType Leaf)) { throw "Cached vanilla client JAR is missing: $VanillaClientJar. Pass -VanillaClientJar; this script never downloads it." }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$taskPath=(Resolve-Path -LiteralPath $JarPath).Path
$taskBefore=Get-Item -LiteralPath $taskPath
$taskHash=(Get-FileHash -LiteralPath $taskPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($NotBeforeUtc -ne [datetime]::MinValue -and $taskBefore.LastWriteTimeUtc -lt $NotBeforeUtc.ToUniversalTime()) { throw 'Artifact is older than -NotBeforeUtc' }
if ($ExpectedSha256 -and $taskHash -ne $ExpectedSha256.ToLowerInvariant()) { throw 'Artifact SHA-256 does not match -ExpectedSha256' }
if ([string]::IsNullOrWhiteSpace($ReportPath)) { $ReportPath = 'reports/genesis-artifact-' + [datetime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff') + '-' + $taskHash.Substring(0,12) + '.json' }
if (-not [System.IO.Path]::IsPathRooted($ReportPath)) { $ReportPath = Join-Path $taskProjectRoot $ReportPath }
$taskReportPath = [System.IO.Path]::GetFullPath($ReportPath)
if (Test-Path -LiteralPath $taskReportPath) { throw "Report already exists; choose a new path: $taskReportPath" }
if (-not (Test-Path -LiteralPath (Split-Path -Parent $taskReportPath) -PathType Container)) { throw 'Report parent directory must already exist' }
$taskJar=[System.IO.Compression.ZipFile]::OpenRead($taskPath)
$taskVanilla=[System.IO.Compression.ZipFile]::OpenRead($VanillaClientJar)
if ($PSVersionTable.PSVersion.Major -lt 6) {
 Add-Type -AssemblyName System.Web.Extensions
 $taskParser=New-Object System.Web.Script.Serialization.JavaScriptSerializer
 $taskParser.MaxJsonLength=16777216
}
function Read-ArtifactJson([string]$Json) {
 if ($PSVersionTable.PSVersion.Major -ge 6) { return ConvertFrom-Json -InputObject $Json -AsHashtable -Depth 100 }
 return $taskParser.DeserializeObject($Json)
}
$taskErrors=New-Object 'System.Collections.Generic.List[string]'
$taskEntries=@{}; $taskBaseEntries=@{}; $taskDocs=@{}; $taskResolved=@{}
$taskParents=New-Object 'System.Collections.Generic.HashSet[string]'
$taskModelsReferenced=New-Object 'System.Collections.Generic.HashSet[string]'
$taskTextures=New-Object 'System.Collections.Generic.HashSet[string]'
function Read-Entry($Entry) {
 $taskReader=New-Object System.IO.StreamReader($Entry.Open(),[System.Text.Encoding]::UTF8)
 try {return $taskReader.ReadToEnd().TrimStart([char]0xFEFF)} finally {$taskReader.Dispose()}
}
function Asset-Path([string]$Id,[string]$Kind,[string]$Suffix) {
 $taskParts=$Id.Split(':',2)
 if ($taskParts.Length -eq 1) {return "assets/minecraft/$Kind/$Id$Suffix"}
 return "assets/$($taskParts[0])/$Kind/$($taskParts[1])$Suffix"
}
function Model-Doc([string]$Id) {
 $taskName=Asset-Path $Id 'models' '.json'
 if ($taskDocs.ContainsKey($taskName)) {return $taskDocs[$taskName]}
 if ($taskBaseEntries.ContainsKey($taskName)) {
  $taskResult=Read-ArtifactJson (Read-Entry $taskBaseEntries[$taskName])
  $taskDocs[$taskName]=$taskResult; return $taskResult
 }
 $taskErrors.Add("Missing model: $Id"); return $null
}
function Resolve-Model([string]$Id,[string[]]$Chain) {
 if ($Id -in @('minecraft:builtin/generated','minecraft:builtin/entity','builtin/generated','builtin/entity')) {return @{textures=@{};elements=@()}}
 if ($taskResolved.ContainsKey($Id)) {return $taskResolved[$Id]}
 if ($Chain -contains $Id) {$taskErrors.Add("Parent model cycle: $Id");return @{textures=@{};elements=@()}}
 $taskDoc=Model-Doc $Id
 if ($null -eq $taskDoc) {return @{textures=@{};elements=@()}}
 $taskTextureMap=@{}; $taskElements=@()
 if ($taskDoc.ContainsKey('parent')) {
  $taskParent=[string]$taskDoc['parent']; [void]$taskParents.Add($taskParent)
  $taskInherited=Resolve-Model $taskParent ($Chain+@($Id))
  foreach ($taskKey in $taskInherited.textures.Keys) {$taskTextureMap[$taskKey]=$taskInherited.textures[$taskKey]}
  $taskElements=$taskInherited.elements
 }
 if ($taskDoc.ContainsKey('textures')) {foreach ($taskKey in $taskDoc['textures'].Keys) {$taskTextureMap[$taskKey]=$taskDoc['textures'][$taskKey]}}
 if ($taskDoc.ContainsKey('elements')) {$taskElements=@($taskDoc['elements'])}
 $taskResult=@{textures=$taskTextureMap;elements=$taskElements};$taskResolved[$Id]=$taskResult;return $taskResult
}
function Check-Texture([string]$Ref,$Map,[string]$Model) {
 $taskCurrent=$Ref;$taskSeen=New-Object 'System.Collections.Generic.HashSet[string]'
 while ($taskCurrent.StartsWith('#')) {
  $taskKey=$taskCurrent.Substring(1)
  if (-not $taskSeen.Add($taskKey)) {$taskErrors.Add("Texture alias cycle: $Model / $Ref");return}
  if (-not $Map.ContainsKey($taskKey)) {$taskErrors.Add("Missing texture alias: $Model / $Ref");return}
  $taskCurrent=[string]$Map[$taskKey]
 }
 if ([string]::IsNullOrEmpty($taskCurrent)) {$taskErrors.Add("Empty texture: $Model");return}
 [void]$taskTextures.Add($taskCurrent)
 $taskName=Asset-Path $taskCurrent 'textures' '.png'
 if (-not $taskEntries.ContainsKey($taskName) -and -not $taskBaseEntries.ContainsKey($taskName)) {$taskErrors.Add("Missing texture: $taskCurrent")}
}
function Check-Models($Value) {
 if ($Value -is [System.Collections.IDictionary]) {
  foreach ($taskKey in $Value.Keys) {
   if ($taskKey -eq 'model' -and $Value[$taskKey] -is [string]) {
    [void]$taskModelsReferenced.Add([string]$Value[$taskKey]);[void](Model-Doc ([string]$Value[$taskKey]))
   } else {Check-Models $Value[$taskKey]}
  }
 } elseif ($Value -is [System.Array]) {foreach ($taskItem in $Value) {Check-Models $taskItem}}
}
function Class-Text([string]$Name) {
 $taskInput=$taskEntries[$Name].Open();$taskMemory=New-Object System.IO.MemoryStream
 try {$taskInput.CopyTo($taskMemory);return [System.Text.Encoding]::UTF8.GetString($taskMemory.ToArray())}
 finally {$taskInput.Dispose();$taskMemory.Dispose()}
}
try {
 foreach ($taskEntry in $taskJar.Entries) {$taskEntries[$taskEntry.FullName]=$taskEntry}
 foreach ($taskEntry in $taskVanilla.Entries) {$taskBaseEntries[$taskEntry.FullName]=$taskEntry}
 $taskJsonEntries=@($taskJar.Entries | Where-Object {$_.FullName.EndsWith('.json')})
 foreach ($taskEntry in $taskJsonEntries) {
  try {$taskDocs[$taskEntry.FullName]=Read-ArtifactJson (Read-Entry $taskEntry)}
  catch {$taskErrors.Add("Invalid JAR JSON: $($taskEntry.FullName)")}
 }
 $taskSourceJson=@(Get-ChildItem -LiteralPath (Join-Path $taskProjectRoot 'minecraft-mod/src/main/resources') -Recurse -File -Filter '*.json')
 foreach ($taskFile in $taskSourceJson) {
  try {[void](Read-ArtifactJson ([System.IO.File]::ReadAllText($taskFile.FullName).TrimStart([char]0xFEFF)))}
  catch {$taskErrors.Add("Invalid source JSON: $($taskFile.FullName)")}
 }
 $taskModelFiles=@($taskJsonEntries | Where-Object {$_.FullName.StartsWith('assets/genesis/models/')})
 $taskGeometry=@()
 foreach ($taskEntry in $taskModelFiles) {
  $taskId='genesis:'+$taskEntry.FullName.Substring('assets/genesis/models/'.Length).Replace('.json','')
  $taskModel=Resolve-Model $taskId @()
  foreach ($taskRef in $taskModel.textures.Values) {Check-Texture $taskRef $taskModel.textures $taskId}
  foreach ($taskElement in $taskModel.elements) {foreach ($taskFace in $taskElement['faces'].Values) {Check-Texture ([string]$taskFace['texture']) $taskModel.textures $taskId}}
  $taskDoc=$taskDocs[$taskEntry.FullName]
  if ($taskDoc.ContainsKey('elements')) {$taskGeometry += [ordered]@{model=$taskId;elements=@($taskDoc['elements']).Count}}
  Check-Models $taskDoc
 }
 $taskBlockstates=@($taskJsonEntries | Where-Object {$_.FullName.StartsWith('assets/genesis/blockstates/')})
 foreach ($taskEntry in $taskBlockstates) {Check-Models $taskDocs[$taskEntry.FullName]}
 $taskEn=$taskDocs['assets/genesis/lang/en_us.json'];$taskRu=$taskDocs['assets/genesis/lang/ru_ru.json']
 $taskMissingRu=@($taskEn.Keys|Where-Object {-not $taskRu.ContainsKey($_)}|Sort-Object)
 $taskMissingEn=@($taskRu.Keys|Where-Object {-not $taskEn.ContainsKey($_)}|Sort-Object)
 if ($taskMissingRu.Count -or $taskMissingEn.Count) {$taskErrors.Add('Localization key sets differ')}
 foreach ($taskLocale in @($taskEn,$taskRu)) {foreach ($taskKey in $taskLocale.Keys) {if ([string]::IsNullOrWhiteSpace([string]$taskLocale[$taskKey])) {$taskErrors.Add("Empty localization: $taskKey")}}}
 $taskMod=$taskDocs['fabric.mod.json'];$taskEntrypoints=@($taskMod['entrypoints']['main']);$taskClientEntrypoints=@($taskMod['entrypoints']['client'])
 if (($taskEntrypoints -join '|') -cne 'dev.genesis.fabric.GenesisMod|dev.genesis.fabric.live.LiveBridge' -or
   ($taskClientEntrypoints -join '|') -cne 'dev.genesis.fabric.client.GenesisClient' -or
   $taskMod['entrypoints'].Count -ne 2) {$taskErrors.Add('Unexpected production main/client entrypoints')}
 if ($taskMod['id'] -cne 'genesis' -or [string]$taskMod['version'] -like '*$*') {$taskErrors.Add('Unexpected mod id or unexpanded version')}
 foreach ($taskClass in ($taskEntrypoints + $taskClientEntrypoints)) {
  if ([string]::IsNullOrWhiteSpace($taskClass)) { continue }
  if (-not $taskEntries.ContainsKey($taskClass.Replace('.','/')+'.class')) {$taskErrors.Add("Missing entrypoint class: $taskClass")}
 }
 $taskMixinConfig=$taskDocs['genesis.mixins.json'];$taskMixins=@($taskMixinConfig['mixins'])
 $taskExpectedMixins=@('MinecraftServerSaveFailureMixin','HopperInventoryProtectionMixin','FactoryBeltHopperMixin','ScreenInventoryProtectionMixin','InventoryStorageAccess','TransferInventoryProtectionMixin','WorldMutationProtectionMixin','ExplosionWorldMutationProtectionMixin','PistonWorldMutationProtectionMixin','RailMinecartControlMixin','WorldEntityLookupAccessor','DoubleInventoryAccess','FurnaceInventoryProtectionMixin','DispenserInventoryProtectionMixin','GroundVehicleMovementMixin','RailCargoRevisionMixin')
 if (($taskMixins -join '|') -cne ($taskExpectedMixins -join '|')) {$taskErrors.Add('Production mixins differ from the reviewed manifest')}
 if (@($taskMod['mixins']).Count -ne 1 -or $taskMod['mixins'][0] -cne 'genesis.mixins.json') {$taskErrors.Add('Unexpected production mixin configs')}
 foreach ($taskMixin in $taskMixins) {
  $taskName=($taskMixinConfig['package']+'.'+$taskMixin).Replace('.','/')+'.class'
  if (-not $taskEntries.ContainsKey($taskName)) {$taskErrors.Add("Missing mixin: $taskName")}
 }
 if (-not $taskEntries.ContainsKey([string]$taskMixinConfig['refmap'])) {$taskErrors.Add('Missing production refmap')}
 $taskClasses=@($taskEntries.Keys | Where-Object {$_.EndsWith('.class')})
 $taskTestClasses=@($taskClasses | Where-Object {$_ -cmatch '(^|/)[^/]*(GameTests?|Test)(\$[^/]*)?\.class$' -or $_ -cmatch '/(test|tests|gametest|uismoke)/.*\.class$' -or $_ -cmatch '/SettlementFixture\.class$'})
 if ($taskTestClasses.Count) {$taskErrors.Add('Test classes leaked into production JAR')}
 $taskClientClasses=@($taskClasses | Where-Object { $_.StartsWith('dev/genesis/fabric/client/') })
 $taskExpectedClientClasses=@(
  'dev/genesis/fabric/client/FactoryBeltRenderer.class',
  'dev/genesis/fabric/client/FactoryMachineScreen.class',
  'dev/genesis/fabric/client/FactoryMachineScreen$1.class', # javac enum switch table for voltage colours
  'dev/genesis/fabric/client/GenesisClient.class',
  'dev/genesis/fabric/client/GenesisGuideClient.class',
  'dev/genesis/fabric/client/GenesisGuideScreen.class',
  'dev/genesis/fabric/client/GenesisGuideScreen$RecipeLine.class',
  'dev/genesis/fabric/client/GroundVehicleRenderer.class'
 )
 if ((($taskClientClasses | Sort-Object) -join '|') -cne (($taskExpectedClientClasses | Sort-Object) -join '|')) {$taskErrors.Add('Unexpected client renderer/screen class set')}
 $taskCommonClientReferences=@()
 foreach ($taskClass in $taskClasses) {
  if (-not $taskClass.StartsWith('dev/genesis/fabric/client/') -and (Class-Text $taskClass).Contains('dev/genesis/fabric/client/')) { $taskCommonClientReferences += $taskClass }
 }
 if ($taskCommonClientReferences.Count) {$taskErrors.Add('Common class constant pool references a Genesis client class')}
 $taskSourceClientImports=@()
 $taskMainJava=Join-Path $taskProjectRoot 'minecraft-mod/src/main/java'
 foreach ($taskFile in (Get-ChildItem -LiteralPath $taskMainJava -Recurse -File -Filter '*.java')) {
  if ($taskFile.FullName -notmatch '[\\/]dev[\\/]genesis[\\/]fabric[\\/]client[\\/]' -and
      [System.IO.File]::ReadAllText($taskFile.FullName) -match '(net\.minecraft\.client\.|dev\.genesis\.fabric\.client\.)') {$taskSourceClientImports += $taskFile.FullName}
 }
 if ($taskSourceClientImports.Count) {$taskErrors.Add('Common Java source references a client package')}
 if (@($taskEntries.Keys | Where-Object {$_ -cmatch '(^|/)(genesis-gametest|.*gametest.*mixins)\.json$'}).Count) {$taskErrors.Add('GameTest metadata leaked into production JAR')}
 if (@($taskEntries.Keys | Where-Object {$_ -cmatch '(^|/)(genesis-ui-smoke|.*ui-smoke.*mixins)\.json$'}).Count) {$taskErrors.Add('UI smoke metadata leaked into production JAR')}
 foreach ($taskDoc in $taskDocs.Values) {
  if ($taskDoc -is [System.Collections.IDictionary] -and $taskDoc.ContainsKey('id') -and
      $taskDoc['id'] -cin @('genesis-ui-smoke','genesis-gametest')) {$taskErrors.Add('Development test mod ID leaked into production JSON')}
 }
 $taskNested=@()
 foreach ($taskEmbedded in $taskMod['jars']) {
  $taskName=[string]$taskEmbedded['file']
  if (-not $taskEntries.ContainsKey($taskName)) {$taskErrors.Add("Missing declared embedded JAR: $taskName");continue}
  $taskInput=$taskEntries[$taskName].Open();$taskMemory=New-Object System.IO.MemoryStream
  try {$taskInput.CopyTo($taskMemory)} finally {$taskInput.Dispose()}
  $taskMemory.Position=0;$taskInner=New-Object System.IO.Compression.ZipArchive($taskMemory,[System.IO.Compression.ZipArchiveMode]::Read,$true)
  try {
   $taskInnerClasses=@($taskInner.Entries|Where-Object {$_.FullName.EndsWith('.class')})
   $taskInnerTests=@($taskInnerClasses|Where-Object {$_.FullName -cmatch '(^|/)[^/]*(GameTests?|Test)(\$[^/]*)?\.class$' -or $_.FullName -cmatch '/(test|tests|gametest|uismoke)/.*\.class$'})
   if ($taskInnerTests.Count) {$taskErrors.Add("Test classes leaked into $taskName")}
   $taskInnerJson=@($taskInner.Entries|Where-Object {$_.FullName.EndsWith('.json')})
   foreach ($taskEntry in $taskInnerJson) {
    try {
     $taskInnerDoc=Read-ArtifactJson (Read-Entry $taskEntry)
     if ($taskEntry.FullName -cmatch '(^|/)(genesis-ui-smoke|.*ui-smoke.*mixins)\.json$' -or
         ($taskInnerDoc -is [System.Collections.IDictionary] -and $taskInnerDoc.ContainsKey('id') -and $taskInnerDoc['id'] -cin @('genesis-ui-smoke','genesis-gametest'))) {$taskErrors.Add("Development test metadata leaked into $taskName")}
    } catch {$taskErrors.Add("Invalid embedded JSON: $taskName/$($taskEntry.FullName)")}
   }
   $taskNested += [ordered]@{path=$taskName;uncompressedBytes=$taskEntries[$taskName].Length;classCount=$taskInnerClasses.Count;testClassCount=$taskInnerTests.Count;jsonFiles=$taskInnerJson.Count}
  } finally {$taskInner.Dispose();$taskMemory.Dispose()}
 }
 $taskNestedNames=@($taskNested|ForEach-Object {$_.path})
 foreach ($taskName in @("META-INF/jars/persistence-$($taskMod['version']).jar","META-INF/jars/simulation-core-$($taskMod['version']).jar")) {if ($taskNestedNames -notcontains $taskName) {$taskErrors.Add("Missing required embedded dependency: $taskName")}}
 if ($taskNestedNames.Count -ne 2) {$taskErrors.Add('Embedded dependency count differs from two')}
 if (@($taskEntries.Keys | Where-Object {$_.StartsWith('META-INF/jars/') -and $_.EndsWith('.jar')}).Count -ne 2) {$taskErrors.Add('Unexpected undeclared embedded JAR')}
 $taskCritical=[ordered]@{}
 foreach ($taskName in @('FactoryPowerNetwork','FactoryPowerNetwork$Search','FactoryPowerNetwork$Component','FactoryUtilities','FactorySession','FactoryRuntime','FactoryNodeEntity','FactoryBeltView','FactoryBeltScreenHandler')) {
  $taskCritical[$taskName]=$taskEntries.ContainsKey('dev/genesis/fabric/factory/'+$taskName+'.class')
  if (-not $taskCritical[$taskName]) {$taskErrors.Add("Missing current factory class: $taskName")}
 }
 $taskNodeClass=Class-Text 'dev/genesis/fabric/factory/FactoryNodeEntity.class'
 $taskMarkers=[ordered]@{FactoryItemsConstantPresent=$taskNodeClass.Contains('FactoryItems');GenesisFactoryMetadataConstantPresent=$taskNodeClass.Contains('GenesisFactory');note='Constant-pool marker presence only; does not assert serialization behavior'}
 if (-not $taskMarkers.FactoryItemsConstantPresent) {$taskErrors.Add('Native FactoryItems storage marker absent')}
 $taskAfter=Get-Item -LiteralPath $taskPath
 if ($taskBefore.Length -ne $taskAfter.Length -or $taskBefore.LastWriteTimeUtc -ne $taskAfter.LastWriteTimeUtc -or $taskHash -ne (Get-FileHash -LiteralPath $taskPath -Algorithm SHA256).Hash.ToLowerInvariant()) {throw 'Artifact changed during audit'}
 $taskReport=[ordered]@{
  schemaVersion=1;auditedAtUtc=[datetime]::UtcNow.ToString('o')
  auditType='Read-only production artifact structure/resource validation including bounded belt display; no execution or test-pass assertion'
  artifact=[ordered]@{path=$taskPath;bytes=$taskAfter.Length;lastModifiedUtc=$taskAfter.LastWriteTimeUtc.ToString('o');sha256=$taskHash;expectedSha256=$ExpectedSha256;minimumRequiredModifiedUtc=$(if ($NotBeforeUtc -eq [datetime]::MinValue) {$null} else {$NotBeforeUtc.ToUniversalTime().ToString('o')})}
  resources=[ordered]@{jarJsonFiles=$taskJsonEntries.Count;sourceJsonFiles=$taskSourceJson.Count;models=$taskModelFiles.Count;blockstates=$taskBlockstates.Count;distinctParentReferences=$taskParents.Count;distinctModelReferences=$taskModelsReferenced.Count;distinctResolvedTextureReferences=$taskTextures.Count;missingOrInvalidReferenceCount=@($taskErrors|Where-Object {$_ -match 'model|texture|JSON'}).Count;vanillaAssets='Existing local Fabric Loom Minecraft 1.21.1 client JAR; read-only, no downloads';customGeometry=$taskGeometry}
  localization=[ordered]@{englishKeys=$taskEn.Count;russianKeys=$taskRu.Count;keySetsMatch=($taskMissingRu.Count -eq 0 -and $taskMissingEn.Count -eq 0);missingRussian=$taskMissingRu;missingEnglish=$taskMissingEn}
  packaging=[ordered]@{modId=$taskMod['id'];version=$taskMod['version'];entrypoints=[ordered]@{main=$taskEntrypoints;client=$taskClientEntrypoints};clientClasses=$taskClientClasses;commonClientClassReferences=$taskCommonClientReferences;sourceClientImportsOutsideClientPackage=$taskSourceClientImports;mixins=$taskMixins;productionClassCount=$taskClasses.Count;gameTestClassCount=$taskTestClasses.Count;embeddedDependencies=$taskNested;currentFactoryClasses=$taskCritical;factoryStorageMarkers=$taskMarkers}
  result=$(if ($taskErrors.Count -eq 0) {'PASS_STATIC_AUDIT'} else {'FAIL_STATIC_AUDIT'});errors=@($taskErrors)
  limitations=@('Does not assert compilation, runtime behavior, gameplay completeness, GameTest results, FPS or memory-safety guarantees.','Validates JSON syntax and referenced model/texture existence plus resolved texture aliases; does not replace Minecraft rendering or datapack semantic validation.')
 }
 $taskJsonReport=($taskReport|ConvertTo-Json -Depth 40)+[Environment]::NewLine
 $taskReportStream=[System.IO.File]::Open($taskReportPath,[System.IO.FileMode]::CreateNew,[System.IO.FileAccess]::Write,[System.IO.FileShare]::None)
 try {
  $taskReportBytes=(New-Object System.Text.UTF8Encoding($false)).GetBytes($taskJsonReport)
  $taskReportStream.Write($taskReportBytes,0,$taskReportBytes.Length)
 } finally {$taskReportStream.Dispose()}
 [ordered]@{result=$taskReport.result;report=$taskReportPath;artifact=$taskReport.artifact;jarJson=$taskJsonEntries.Count;sourceJson=$taskSourceJson.Count;models=$taskModelFiles.Count;geometryModels=$taskGeometry.Count;translations=$taskEn.Count;classes=$taskClasses.Count;errors=@($taskErrors)}|ConvertTo-Json -Depth 4
} finally {$taskJar.Dispose();$taskVanilla.Dispose()}
if ($taskErrors.Count) { exit 1 }
