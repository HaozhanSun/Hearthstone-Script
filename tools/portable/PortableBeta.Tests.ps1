[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$PackageRoot,[Parameter(Mandatory=$true)][string]$JavaHome,[string]$TestRoot='')
$ErrorActionPreference='Stop'
$script=Join-Path ([IO.Path]::GetFullPath($PackageRoot)) 'Restore-PortableBeta.ps1'
$keep=$TestRoot -ne ''
$temp=if($keep){[IO.Path]::GetFullPath($TestRoot)}else{Join-Path ([IO.Path]::GetTempPath()) ('portable-beta-test-'+[guid]::NewGuid().ToString('N'))}
if(Test-Path -LiteralPath $temp){throw 'Test root must be fresh and empty.'}
$syntheticUser=Join-Path $temp 'Synthetic User Profile'
New-Item -ItemType Directory -Path $syntheticUser | Out-Null
try {
    $package=Get-Content -LiteralPath (Join-Path $PackageRoot 'portable-manifest.json') -Raw | ConvertFrom-Json
    foreach($entry in $package.entries){
      $payload=Join-Path $PackageRoot ([string]$entry.path.Replace('/','\\'))
      if(!(Test-Path -LiteralPath $payload -PathType Leaf) -or (Get-Item -LiteralPath $payload).Length -ne [long]$entry.bytes -or (Get-FileHash -LiteralPath $payload -Algorithm SHA256).Hash.ToLowerInvariant() -ne [string]$entry.sha256){throw "Independent package audit failed for $($entry.path)"}
    }
    if(!($package.entries | Where-Object path -eq 'deployment-manifest.json')){throw 'deployment manifest not packaged'}
    if(!($package.entries | Where-Object path -eq 'config/script.ini') -or !($package.entries | Where-Object path -like 'data/*') -or !($package.entries | Where-Object path -like 'log/*')){throw 'config, data, or copied junction logs missing'}
    if(!($package.directories | ForEach-Object { $_.Replace('\','/') } | Where-Object { $_ -eq 'data/cardgroup' })){throw 'empty cardgroup directory is not represented in the manifest'}
    if(@($package.entries | Where-Object path -match '\.zip$').Count -gt 0){throw 'historical build ZIP was included'}
    if(@($package.entries | Where-Object { $_.path -match '^hs-script_.*\.jar$' }).Count -ne 1){throw 'portable root must contain only the manifest-selected JAR'}
    foreach($attack in @('..\escape.txt','C:\outside.txt','folder\..\escape.txt')){
      $fixture=Join-Path $temp ('unsafe-'+[guid]::NewGuid().ToString('N')); New-Item -ItemType Directory -Path $fixture | Out-Null
      $unsafe=[ordered]@{schema=1;appJar=$attack;appJarSha256=('0'*64);directories=@();entries=@([pscustomobject]@{path=$attack;bytes=0;sha256=('0'*64)})}
      $unsafe | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $fixture 'portable-manifest.json') -Encoding UTF8
      try { & $script -PackageRoot $fixture -DestinationRoot (Join-Path $syntheticUser 'Hearthstone Script Beta') -JavaHome $JavaHome -VerifyOnly; throw 'unsafe manifest path was accepted' }
      catch { if($_.Exception.Message -notmatch 'normalized relative path'){throw} }
    }
    $fixture=Join-Path $temp ('unsafe-directory-'+[guid]::NewGuid().ToString('N')); New-Item -ItemType Directory -Path $fixture | Out-Null
    $unsafeDirectory=[ordered]@{schema=1;appJar='safe.txt';appJarSha256=('0'*64);directories=@('..\\outside');entries=@([pscustomobject]@{path='safe.txt';bytes=0;sha256=('0'*64)})}
    $unsafeDirectory | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $fixture 'portable-manifest.json') -Encoding UTF8
    try { & $script -PackageRoot $fixture -DestinationRoot (Join-Path $syntheticUser 'Hearthstone Script Beta') -JavaHome $JavaHome -VerifyOnly; throw 'unsafe manifest directory was accepted' }
    catch { if($_.Exception.Message -notmatch 'normalized relative path'){throw} }
    $safe=Join-Path $syntheticUser 'Hearthstone Script Beta'
    $syntheticGame=Join-Path $syntheticUser 'Games\Hearthstone'; $syntheticPlatform=Join-Path $syntheticUser 'AppData\Battle.net'
    $result=@(& $script -PackageRoot $PackageRoot -DestinationRoot $safe -JavaHome $JavaHome -GamePath (Join-Path $syntheticUser 'Games\Hearthstone') -PlatformPath (Join-Path $syntheticUser 'AppData\Battle.net') -VerifyOnly 2>&1)
    $desktop=Join-Path $syntheticUser 'Desktop'; $start=Join-Path $syntheticUser 'Start Menu'; $taskbar=Join-Path $syntheticUser 'Taskbar'
    & $script -PackageRoot $PackageRoot -DestinationRoot $safe -JavaHome $JavaHome -GamePath $syntheticGame -PlatformPath $syntheticPlatform -CreateShortcuts -DesktopDirectory $desktop -StartMenuDirectory $start -TaskbarLinkDirectory $taskbar
    if(!(Test-Path -LiteralPath (Join-Path $safe 'config\script.ini'))){throw 'config missing after extraction'}
    if(!(Test-Path -LiteralPath (Join-Path $safe 'data\statistics.db'))){throw 'statistics database missing after extraction'}
    if(!(Test-Path -LiteralPath (Join-Path $safe 'data\cardgroup') -PathType Container)){throw 'empty cardgroup data directory was not preserved'}
    if(@(Get-ChildItem -LiteralPath $safe -File -Filter 'hs_cards.db*').Count -lt 2){throw 'card database backup snapshots missing'}
    if(!(Test-Path -LiteralPath (Join-Path $safe 'log'))){throw 'copied log directory missing'}
    $active=Get-Content -LiteralPath (Join-Path $safe 'config\script.ini') -Raw
    if($active -notmatch '(?im)^\s*START_ON_OPEN\s*=\s*false\s*$'){throw 'auto-start was not disabled'}
    if($active -notmatch ('(?im)^\s*GAME_PATH\s*=\s*'+[regex]::Escape($syntheticGame)+'\s*$') -or $active -notmatch ('(?im)^\s*PLATFORM_PATH\s*=\s*'+[regex]::Escape($syntheticPlatform)+'\s*$')){throw 'machine-specific game/platform paths were not rebased'}
    $identity=@(& (Join-Path $safe 'launch-portable.ps1') -PassiveVerify 2>&1)
    if(($identity -join ' ') -notmatch 'PASS passive identity:.*no process started'){throw 'passive identity verification failed'}
    if(Test-Path -LiteralPath (Join-Path $safe 'hs-script.pid.json')){throw 'unexpected source process marker copied'}
    $report=Get-Content -LiteralPath (Join-Path $safe 'portable-restore-report.json') -Raw | ConvertFrom-Json
    if($report.applicationStarted -or $report.gameStarted){throw 'restore report says an app/game was started'}
    if($report.javaMajor -lt 25 -or $report.javaHome -ne [IO.Path]::GetFullPath($JavaHome) -or !(Test-Path -LiteralPath $report.javaExe -PathType Leaf) -or !(Test-Path -LiteralPath $report.javawExe -PathType Leaf)){throw 'validated Java CLI/GUI runtime paths missing from report'}
    $ws=New-Object -ComObject WScript.Shell
    foreach($dir in @($desktop,$start,$taskbar)){
      $link=$ws.CreateShortcut((Join-Path $dir 'Hearthstone Script Beta Portable.lnk'))
      if($link.TargetPath -notlike '*\wscript.exe' -or $link.WorkingDirectory -ne $safe -or $link.Arguments -notlike '*launch-as-admin.vbs* -Start*'){throw 'machine-local shortcut target/args/working directory invalid'}
    }
    Write-Output ('PASS: fresh synthetic-user restore and machine-local shortcut checks; package hashes/config/data/log; passive app identity; no app/game process. TestRoot={0}' -f $temp)
}
finally { if(!$keep){Remove-Item -LiteralPath $temp -Recurse -Force} }
