[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$PackageRoot,
    [Parameter(Mandatory = $true)][string]$DestinationRoot,
    [Parameter(Mandatory = $true)][string]$JavaHome,
    [string]$GamePath = '',
    [string]$PlatformPath = '',
    [switch]$VerifyOnly,
    [switch]$CreateShortcuts,
    [string]$DesktopDirectory,
    [string]$StartMenuDirectory,
    [string]$TaskbarLinkDirectory
)

$ErrorActionPreference = 'Stop'
function Resolve-PortableContainedPath([string]$Root,[string]$RelativePath) {
    if ([string]::IsNullOrWhiteSpace($RelativePath)) { throw 'Portable manifest path is empty.' }
    $portable = $RelativePath.Replace('/','\')
    if ([IO.Path]::IsPathRooted($portable) -or $portable -match '(^|\\)\.{1,2}(\\|$)' -or $portable -match '(^|\\)[A-Za-z]:' -or $portable.Contains('\\') -or $portable.EndsWith('\')) { throw "Portable manifest path must be a normalized relative path: $RelativePath" }
    $base = [IO.Path]::GetFullPath($Root).TrimEnd('\') + '\'
    $full = [IO.Path]::GetFullPath([IO.Path]::Combine($base,$portable))
    if (!$full.StartsWith($base,[StringComparison]::OrdinalIgnoreCase)) { throw "Portable manifest path escapes its root: $RelativePath" }
    return $full
}
$source = [IO.Path]::GetFullPath($PackageRoot)
$destination = [IO.Path]::GetFullPath($DestinationRoot).TrimEnd('\')
if ((Split-Path -Leaf $destination) -cne 'Hearthstone Script Beta') { throw 'Destination folder must be named Hearthstone Script Beta to satisfy deployment identity checks.' }
$manifestFile = Join-Path $source 'portable-manifest.json'
if (!(Test-Path -LiteralPath $manifestFile -PathType Leaf)) { throw 'Portable manifest is missing.' }
$manifest = Get-Content -LiteralPath $manifestFile -Raw | ConvertFrom-Json
$seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
foreach ($entry in $manifest.entries) {
    $safeSource = Resolve-PortableContainedPath $source ([string]$entry.path)
    if (!$seen.Add($safeSource)) { throw "Duplicate portable manifest file path: $($entry.path)" }
    [void](Resolve-PortableContainedPath $destination ([string]$entry.path))
}
foreach ($directory in $manifest.directories) {
    [void](Resolve-PortableContainedPath $source ([string]$directory))
    [void](Resolve-PortableContainedPath $destination ([string]$directory))
}
$safeAppJar = Resolve-PortableContainedPath $source ([string]$manifest.appJar)
[void](Resolve-PortableContainedPath $destination ([string]$manifest.appJar))
foreach ($entry in $manifest.entries) {
    $path = Resolve-PortableContainedPath $source ([string]$entry.path)
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required package file missing: $($entry.path)" }
    if ((Get-Item -LiteralPath $path).Length -ne [long]$entry.bytes) { throw "Package size mismatch: $($entry.path)" }
    if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$entry.sha256) { throw "Package hash mismatch: $($entry.path)" }
}
$appJar = $safeAppJar
if ((Get-FileHash -LiteralPath $appJar -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$manifest.appJarSha256) { throw 'Selected application artifact hash mismatch.' }
$java = Join-Path ([IO.Path]::GetFullPath($JavaHome)) 'bin\java.exe'
$javaw = Join-Path ([IO.Path]::GetFullPath($JavaHome)) 'bin\javaw.exe'
if (!(Test-Path -LiteralPath $java -PathType Leaf) -or !(Test-Path -LiteralPath $javaw -PathType Leaf)) { throw 'Java 25+ java.exe and javaw.exe are required; select the installed Windows JDK/JRE home.' }
$versionText = (& $java -version 2>&1 | Out-String)
if ($versionText -notmatch 'version\s+"(?<major>\d+)') { throw 'Java version could not be identified.' }
$javaMajor = [int]$Matches.major
if ($javaMajor -lt 25) { throw 'Java 25 or newer is required.' }
if ($VerifyOnly) {
    foreach ($required in @('config','data','lib','plugin','resources','aot','rollback-backups','log')) {
        if (!($manifest.entries | Where-Object { $_.path -like "$required/*" })) { throw "Portable package has no $required content." }
    }
    foreach ($directory in $manifest.directories) { if (!(Test-Path -LiteralPath (Resolve-PortableContainedPath $source ([string]$directory)) -PathType Container)) { throw "Package directory missing: $directory" } }
    Write-Output ('PASS: {0} packaged files verified; selected artifact {1}; Java {2}; no application started.' -f $manifest.entries.Count,$manifest.appJar,$javaMajor)
    return
}
if (Test-Path -LiteralPath $destination) { throw "Destination already exists; restore will not overwrite existing user data: $destination" }
New-Item -ItemType Directory -Path $destination | Out-Null
try {
    foreach ($directory in $manifest.directories) {
        $relativeDirectory = [string]$directory.Replace('/','\')
        $packagedDirectory = Resolve-PortableContainedPath $source ([string]$directory)
        if (!(Test-Path -LiteralPath $packagedDirectory -PathType Container)) { throw "Package directory missing: $directory" }
        New-Item -ItemType Directory -Path (Resolve-PortableContainedPath $destination ([string]$directory)) -Force | Out-Null
    }
    foreach ($entry in $manifest.entries) {
        $relative = [string]$entry.path.Replace('/','\')
        $target = Resolve-PortableContainedPath $destination ([string]$entry.path)
        New-Item -ItemType Directory -Path (Split-Path -Parent $target) -Force | Out-Null
        Copy-Item -LiteralPath (Resolve-PortableContainedPath $source ([string]$entry.path)) -Destination $target
    }
    foreach ($entry in $manifest.entries) {
        $relative = [string]$entry.path.Replace('/','\')
        $target = Resolve-PortableContainedPath $destination ([string]$entry.path)
        if ((Get-Item -LiteralPath $target).Length -ne [long]$entry.bytes -or (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$entry.sha256) { throw "Copied file failed pre-rebase verification: $($entry.path)" }
    }
    Set-Content -LiteralPath (Join-Path $destination '.portable-java-home') -Value ([IO.Path]::GetFullPath($JavaHome)) -Encoding UTF8
    # Rebase known source install/profile prefixes in text settings without displaying values.
    $sourceRoot = [string]$manifest.sourceRuntimeRoot
    foreach ($file in Get-ChildItem -LiteralPath (Join-Path $destination 'config') -File -Recurse) {
        if ($file.Extension -notin @('.ini','.properties','.json','.xml','.yml','.yaml','.txt')) { continue }
        $text = [IO.File]::ReadAllText($file.FullName)
        $text = $text.Replace($sourceRoot,$destination).Replace($sourceRoot.Replace('\','/'),$destination.Replace('\','/'))
        if ($file.Extension -eq '.ini') {
            $text = [regex]::Replace($text,'(?im)^(\s*GAME_PATH\s*=\s*).*$','$1' + $GamePath)
            $text = [regex]::Replace($text,'(?im)^(\s*PLATFORM_PATH\s*=\s*).*$','$1' + $PlatformPath)
        }
        [IO.File]::WriteAllText($file.FullName,$text,[Text.UTF8Encoding]::new($false))
    }
    $launch = Join-Path $destination 'launch-portable.ps1'
    $baseLauncher = Get-Content -LiteralPath (Join-Path $destination 'launch-newest-as-admin.ps1') -Raw
    $baseLauncher = [regex]::Replace($baseLauncher,'(?m)^\$javaPath\s*=.*$',"`$portableJavaHome = Get-Content -LiteralPath (Join-Path `$scriptDirectory '.portable-java-home') -Raw`r`n`$javaPath = Join-Path `$portableJavaHome.Trim() 'bin\javaw.exe'",1)
    if ($baseLauncher -notmatch '\$portableJavaHome') { throw 'Could not rebase Java launcher path.' }
    $baseLauncher = $baseLauncher.Replace("`$diagnosticArchiveRoot = 'D:\HearthstoneScriptArchives'", "`$diagnosticArchiveRoot = Join-Path `$scriptDirectory 'log\archives'")
    [IO.File]::WriteAllText((Join-Path $destination 'launch-newest-as-admin.ps1'),$baseLauncher,[Text.UTF8Encoding]::new($false))
    $launcherWrapper = @'
[CmdletBinding()]
param([switch]$Start,[switch]$PassiveVerify,[Parameter(ValueFromRemainingArguments=$true)][string[]]$ApplicationArguments=@())
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $MyInvocation.MyCommand.Path
if($PassiveVerify){
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $m=Get-Content -LiteralPath (Join-Path $root 'deployment-manifest.json') -Raw | ConvertFrom-Json
  $jar=Join-Path $root ([string]$m.appJar)
  if((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$m.appJarSha256){throw 'manifest artifact hash mismatch'}
  $zip=[IO.Compression.ZipFile]::OpenRead($jar)
  try{$entry=$zip.GetEntry('build.info');if($null -eq $entry){throw 'embedded build identity missing'};$reader=[IO.StreamReader]::new($entry.Open());try{$build=@{};foreach($line in ($reader.ReadToEnd() -split "`r?`n")){if($line -match '^([^=]+)=(.*)$'){$build[$Matches[1]]=$Matches[2]}}}finally{$reader.Dispose()}}finally{$zip.Dispose()}
  if($build.channel -cne [string]$m.releaseChannel -or $build.buildTimestampPacific -cne [string]$m.buildTimestampPacific){throw 'embedded app identity disagrees with deployment manifest'}
  Write-Output ('PASS passive identity: channel={0}; version={1}; buildTime={2}; sha256={3}; no process started' -f $build.channel,$build.version,$build.buildTimestampPacific,$m.appJarSha256)
  return
}
if(-not $Start){Write-Output 'Passive mode. Supply -Start to open the app; auto-start is disabled in the migrated configuration.'; return}
& (Join-Path $root 'launch-newest-as-admin.ps1') @ApplicationArguments
'@
    [IO.File]::WriteAllText($launch,$launcherWrapper,[Text.UTF8Encoding]::new($false))
    $vbs = Get-Content -LiteralPath (Join-Path $destination 'launch-as-admin.vbs') -Raw
    $vbs = $vbs.Replace('"launch-newest-as-admin.ps1"','"launch-portable.ps1"')
    [IO.File]::WriteAllText((Join-Path $destination 'launch-as-admin.vbs'),$vbs,[Text.UTF8Encoding]::new($false))
    if ((Get-FileHash -LiteralPath (Resolve-PortableContainedPath $destination ([string]$manifest.appJar)) -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$manifest.appJarSha256) { throw 'Restored selected artifact hash mismatch.' }
    if ($CreateShortcuts) {
        $dirs = @($DesktopDirectory,$StartMenuDirectory,$TaskbarLinkDirectory) | Where-Object { $_ }
        if (!$dirs.Count) { throw 'Provide one or more machine-local shortcut directories.' }
        $shell = New-Object -ComObject WScript.Shell
        foreach ($dir in $dirs) {
            New-Item -ItemType Directory -Path $dir -Force | Out-Null
            $linkPath = Join-Path $dir 'Hearthstone Script Beta Portable.lnk'
            if (Test-Path -LiteralPath $linkPath) { throw "Shortcut already exists; restore will not overwrite it: $linkPath" }
            $link = $shell.CreateShortcut($linkPath)
            $link.TargetPath = (Join-Path $env:SystemRoot 'System32\wscript.exe')
            $link.Arguments = '"' + (Join-Path $destination 'launch-as-admin.vbs') + '" -Start'
            $link.WorkingDirectory = $destination
            $link.Save()
        }
    }
    $restoredRecords=@(Get-ChildItem -LiteralPath $destination -File -Recurse | Where-Object Name -ne 'portable-restore-report.json' | ForEach-Object { [pscustomobject]@{path=$_.FullName.Substring($destination.Length).TrimStart('\').Replace('\','/');bytes=$_.Length;sha256=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()} })
    $restoredRecords | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $destination '.portable-restored-manifest.json') -Encoding UTF8
    $report=[ordered]@{schema=1;status='verified';destination=$destination;artifact=[string]$manifest.appJar;artifactSha256=[string]$manifest.appJarSha256;javaHome=[IO.Path]::GetFullPath($JavaHome);javaExe=$java;javawExe=$javaw;javaMajor=$javaMajor;verifiedFileCount=$manifest.entries.Count;restoredInventoryCount=$restoredRecords.Count;directoryCount=$manifest.directories.Count;configFileCount=@(Get-ChildItem -LiteralPath (Join-Path $destination 'config') -File -Recurse).Count;dataFileCount=@(Get-ChildItem -LiteralPath (Join-Path $destination 'data') -File -Recurse).Count;logFileCount=@(Get-ChildItem -LiteralPath (Join-Path $destination 'log') -File -Recurse).Count;configurationStartOnOpen='false';gamePathProvided=[bool]$GamePath;platformPathProvided=[bool]$PlatformPath;applicationStarted=$false;gameStarted=$false;createdAtUtc=[DateTime]::UtcNow.ToString('o')}
    $report | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $destination 'portable-restore-report.json') -Encoding UTF8
    Write-Output ('PASS: restored {0} files to {1}; config/data/log included; Java {2}; launcher is explicit user-start only.' -f $manifest.entries.Count,$destination,$javaMajor)
}
catch { Remove-Item -LiteralPath $destination -Recurse -Force; throw }
