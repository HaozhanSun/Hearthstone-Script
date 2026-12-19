[CmdletBinding()]
param([switch]$LiveTaskSchedulerProbe)

$ErrorActionPreference = 'Stop'
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw "ASSERTION_FAILED: $Message" }
}

$projectRoot = Split-Path -Parent $PSScriptRoot
$source = Join-Path $projectRoot 'hs-script-app\src\main\resources\bat\diagnostic-retention.ps1'
$deploySource = Join-Path $projectRoot 'build-and-deploy.ps1'
$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("hs-retention-test-" + [guid]::NewGuid().ToString('N'))
$runtimeRoot = Join-Path $tempRoot 'Hearthstone Script'
New-Item -ItemType Directory -Path $runtimeRoot -Force | Out-Null

try {
    $manifest = [ordered]@{ releaseChannel = 'stable'; runtimeDirectoryName = 'Hearthstone Script' }
    $manifest | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $runtimeRoot 'deployment-manifest.json') -Encoding UTF8
    Copy-Item -LiteralPath $source -Destination (Join-Path $runtimeRoot 'diagnostic-retention.ps1')
    $sourceText = Get-Content -LiteralPath $source -Raw

    $taskPlan = & $source -Channel stable -RuntimeRoot $runtimeRoot -DescribeTask
    $userName = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $userSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    Assert-True ($taskPlan.Name -eq "HearthstoneScript.DiagnosticRetention.$userSid.stable") 'task name is isolated by user and channel'
    Assert-True ($taskPlan.Execute -like '*\powershell.exe') 'task uses Windows PowerShell without launching the app'
    Assert-True ($taskPlan.Arguments -like '*-WindowStyle Hidden*-NonInteractive*diagnostic-retention.ps1*-Channel stable*') 'task runs the checked-in cleaner hidden and without an app UI'
    Assert-True (($taskPlan.DailyTriggerHours -join ',') -eq '00:00,06:00,12:00,18:00') 'task is scheduled every six hours'
    Assert-True ($taskPlan.LogonTriggerCount -eq 1) 'task catches up at user logon'
    Assert-True ($taskPlan.LogonTriggerUserIds -contains $userName) 'logon trigger is scoped to the current user so a standard token can register it'
    Assert-True ($taskPlan.StartWhenAvailable) 'task catches up missed runs after sleep or scheduler unavailability'
    Assert-True ($taskPlan.LogonType -eq 'Interactive') 'task uses the current standard-user session without storing a password'
    Assert-True ($taskPlan.UserId -eq $userName) 'task runs only as the deploying user'
    Assert-True ($sourceText -match 'Resolve-TaskAccountSid' -and $sourceText -match 'Export-ScheduledTask') 'live verifier resolves normalized principal names and reads scoped logon identity from task XML'
    Assert-True ($taskPlan.RunLevel -eq 'Limited') 'task runs without elevation'
    Assert-True ($sourceText -match 'Get-HsScriptDiagnosticLogDirectory' -and $sourceText -match 'Get-HsScriptDiagnosticArtifactRoot') 'retention entrypoint reconstructs channel-safe external roots for Stable, Beta, and RC'

    foreach ($channelInfo in @(
        [pscustomobject]@{ Channel = 'beta'; RuntimeName = 'Hearthstone Script Beta' },
        [pscustomobject]@{ Channel = 'release-candidate'; RuntimeName = 'Hearthstone Script Release Candidate' }
    )) {
        $otherRuntime = Join-Path $tempRoot $channelInfo.RuntimeName
        New-Item -ItemType Directory -Path $otherRuntime -Force | Out-Null
        $otherManifest = [ordered]@{ releaseChannel = $channelInfo.Channel; runtimeDirectoryName = $channelInfo.RuntimeName }
        $otherManifest | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $otherRuntime 'deployment-manifest.json') -Encoding UTF8
        $otherTaskPlan = & $source -Channel $channelInfo.Channel -RuntimeRoot $otherRuntime -DescribeTask
        Assert-True ($otherTaskPlan.Name -eq "HearthstoneScript.DiagnosticRetention.$userSid.$($channelInfo.Channel)") "task name isolates user and $($channelInfo.Channel)"
        Assert-True ($otherTaskPlan.Arguments -like "*-Channel $($channelInfo.Channel)*") "task arguments isolate $($channelInfo.Channel)"
        Assert-True (($otherTaskPlan.DailyTriggerHours -join ',') -eq '00:00,06:00,12:00,18:00') "task cadence applies to $($channelInfo.Channel)"
    }
    $deployText = Get-Content -LiteralPath $deploySource -Raw
    Assert-True ($deployText.Contains("'diagnostic-retention.ps1'")) 'release path copies the cleaner entrypoint'
    Assert-True ($deployText.Contains('-InstallTask -VerifyTask')) 'release path installs and verifies the task'

    $sharedRoot = Join-Path $tempRoot 'Hearthstone\Logs'
    $sharedSibling = Join-Path $tempRoot 'Hearthstone\LogsSibling'
    $sharedExpired = Join-Path $sharedRoot 'Power.log'
    $sharedFresh = Join-Path $sharedRoot 'fresh.log'
    $sharedLocked = Join-Path $sharedRoot 'LoadingScreen.log'
    $sharedDisallowed = Join-Path $sharedRoot 'Settings.json'
    $sharedUnrelated = Join-Path $sharedRoot 'unrelated.bin'
    $sharedDisappearing = Join-Path $sharedRoot 'rotation-race.log'
    $disappearingDirectory = Join-Path $sharedRoot 'rotated-directory'
    $parentDisappearing = Join-Path $disappearingDirectory 'parent-race.log'
    $sharedOutside = Join-Path $sharedSibling 'outside.log'
    $archiveRoot = Join-Path $tempRoot 'HearthstoneScriptArchives'
    $archiveOld = Join-Path $archiveRoot 'C-volume-reclaim-20260101-000000\Stable\mcts-replay\old.jsonl'
    $archiveFresh = Join-Path $archiveRoot 'C-volume-reclaim-20260101-000000\Stable\unknown-states\fresh.png'
    $archiveForbidden = Join-Path $archiveRoot 'C-volume-reclaim-20260101-000000\Stable\config\settings.json'
    $archiveOtherChannel = Join-Path $archiveRoot 'C-volume-reclaim-20260101-000000\ReleaseCandidate\mcts-replay\old.jsonl'
    $logRoot = Join-Path $runtimeRoot 'log'
    New-Item -ItemType Directory -Path $logRoot -Force | Out-Null
    $expired = Join-Path $logRoot 'hs_script-old.log'
    $fresh = Join-Path $logRoot 'debug-screenshots\fresh.png'
    $active = Join-Path $logRoot 'hs_script.log'
    $settings = Join-Path $logRoot 'config\settings.json'
    $evidence = Join-Path $runtimeRoot 'evidence\e2e\old.png'
    $ocr = Join-Path $runtimeRoot 'ocr_res\old.png'
    $ocrJson = Join-Path $runtimeRoot 'ocr_res\state.json'
    $mouseTrace = Join-Path $runtimeRoot 'debug\mouse\old.csv'
    $otherDebug = Join-Path $runtimeRoot 'debug\other\old.png'
    $resourceImage = Join-Path $runtimeRoot 'resources\old.png'
    foreach ($path in @($expired, $fresh, $active, $settings, $evidence, $ocr, $ocrJson, $mouseTrace, $otherDebug, $resourceImage, $sharedExpired, $sharedFresh, $sharedLocked, $sharedDisallowed, $sharedOutside, $sharedUnrelated, $sharedDisappearing, $parentDisappearing)) {
        New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
        [System.IO.File]::WriteAllText($path, 'test')
    }
    $localNow = [datetime]::Now
    $now = $localNow.Date.AddHours($localNow.Hour).AddMinutes(30).ToUniversalTime()
    [System.IO.File]::SetLastWriteTimeUtc($expired, $now.AddDays(-31))
    foreach ($path in @($active, $settings, $evidence, $ocr, $ocrJson, $mouseTrace, $otherDebug, $resourceImage, $sharedExpired, $sharedLocked, $sharedDisallowed, $sharedOutside, $sharedUnrelated, $sharedDisappearing, $parentDisappearing)) {
        [System.IO.File]::SetLastWriteTimeUtc($path, $now.AddDays(-31))
    }

    [System.IO.File]::SetLastWriteTimeUtc($sharedFresh, $now.AddDays(-1))
    $lockStream = [System.IO.File]::Open($sharedLocked, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    $deniedDirectory = Join-Path (Join-Path $runtimeRoot 'evidence') 'denied-fixture'
    New-Item -ItemType Directory -Path $deniedDirectory -Force | Out-Null
    [System.IO.File]::WriteAllText((Join-Path $deniedDirectory 'unrelated.txt'), 'must remain')
    $deniedAcl = Get-Acl -LiteralPath $deniedDirectory
    $deniedAclOriginal = $deniedAcl.GetSecurityDescriptorBinaryForm()
    $denyRule = [System.Security.AccessControl.FileSystemAccessRule]::new([System.Security.Principal.SecurityIdentifier]::new($userSid), [System.Security.AccessControl.FileSystemRights]::ListDirectory, [System.Security.AccessControl.AccessControlType]::Deny)
    $deniedAcl.AddAccessRule($denyRule)
    Set-Acl -LiteralPath $deniedDirectory -AclObject $deniedAcl
    try {
        $output = & $source -Channel stable -RuntimeRoot $runtimeRoot -NowUtc $now -SharedGameLogRoot $sharedRoot -TestOnlyDisappearBeforeDeletePath $sharedDisappearing -TestOnlyDisappearParentBeforeMetadataPath $parentDisappearing
    } finally {
        $lockStream.Dispose()
        $restoreAcl = Get-Acl -LiteralPath $deniedDirectory
        $restoreAcl.SetSecurityDescriptorBinaryForm($deniedAclOriginal)
        Set-Acl -LiteralPath $deniedDirectory -AclObject $restoreAcl
    }
    Assert-True (-not (Test-Path -LiteralPath $expired)) 'manual entrypoint deletes only expired allowed diagnostics'
    Assert-True (Test-Path -LiteralPath $fresh) 'manual entrypoint retains fresh diagnostics'
    Assert-True (Test-Path -LiteralPath $active) 'manual entrypoint retains active app log'
    Assert-True (Test-Path -LiteralPath $settings) 'manual entrypoint retains nested settings data'
    Assert-True (-not (Test-Path -LiteralPath $evidence)) 'manual entrypoint cleans approved evidence root outside log'
    Assert-True (-not (Test-Path -LiteralPath $ocr)) 'manual entrypoint cleans approved OCR screenshot root'
    Assert-True (-not (Test-Path -LiteralPath $mouseTrace)) 'manual entrypoint cleans approved debug mouse traces'
    Assert-True (Test-Path -LiteralPath $ocrJson) 'OCR root accepts PNG only'
    Assert-True (Test-Path -LiteralPath $otherDebug) 'neighboring debug directories remain out of scope'
    Assert-True (Test-Path -LiteralPath $resourceImage) 'application resources remain out of scope'
    Assert-True (-not (Test-Path -LiteralPath $sharedExpired)) 'expired game .log files under the exact shared root are cleaned'
    Assert-True (Test-Path -LiteralPath $sharedFresh) 'fresh shared game logs are retained'
    Assert-True (Test-Path -LiteralPath $sharedLocked) 'open shared game logs are retained'
    Assert-True (-not (Test-Path -LiteralPath $sharedDisappearing)) 'disappearing fixture is removed only by the bounded test hook'
    Assert-True (-not (Test-Path -LiteralPath $disappearingDirectory)) 'parent-disappearance fixture directory is removed only by the bounded test hook'
    Assert-True (Test-Path -LiteralPath $sharedUnrelated) 'unrelated non-diagnostic file remains untouched'
    Assert-True (Test-Path -LiteralPath $sharedDisallowed) 'non-log files under the shared game root are retained'
    Assert-True (Test-Path -LiteralPath $sharedOutside) 'neighboring Hearthstone directories are never scanned'
    Assert-True (($output -join ' ') -match 'deleted=5') 'manual entrypoint reports its cleanup count'
    $summaryName = 'diagnostic-retention-' + $now.ToLocalTime().ToString('yyyyMMdd-HH') + '.log'
    $summaryPath = Join-Path $logRoot $summaryName
    Assert-True (Test-Path -LiteralPath $summaryPath -PathType Leaf) 'manual entrypoint persists a summary under the approved runtime log root'
    Assert-True ((Get-Content -LiteralPath $summaryPath -Raw) -match 'channel=stable.*deleted=5.*errors=0') 'durable summary records deleted count and errors'
    $summaryText = Get-Content -LiteralPath $summaryPath -Raw
    Assert-True ($summaryText -match 'DIAGNOSTIC_RETENTION_ROOT root=shared-game-logs .*locked=1 .*disappeared=2 .*errors=0') 'locked and both disappearing-file races are visible in root skip counters'
    Assert-True ($summaryText -match 'DIAGNOSTIC_RETENTION_ROOT root=evidence .*errors=1') 'inaccessible directory is counted as a genuine root error'
    Assert-True ($summaryText -match 'DIAGNOSTIC_RETENTION_ERROR count=1 key=evidence\|enumerate\|System\.UnauthorizedAccessException\|0x[0-9A-F]+ samplePaths=.*denied-fixture') ('inaccessible directory is grouped by root, stage, type, HRESULT, and path: ' + ((Get-Content -LiteralPath $summaryPath | Where-Object { $_ -like 'DIAGNOSTIC_RETENTION_ERROR*' }) -join ';'))
    Assert-True ((Get-Content -LiteralPath $summaryPath -Raw) -match 'DIAGNOSTIC_RETENTION_ROOT root=shared-game-logs .*locked=1') ('production invoker reports a locked file under its exact root: ' + ((Get-Content -LiteralPath $summaryPath | Where-Object { $_ -like 'DIAGNOSTIC_RETENTION_ROOT root=shared-game-logs*' -or $_ -like 'DIAGNOSTIC_RETENTION_ERROR*' }) -join ';'))
    Assert-True (([System.IO.Path]::GetFullPath($summaryPath)).StartsWith(([System.IO.Path]::GetFullPath($logRoot) + '\'), [System.StringComparison]::OrdinalIgnoreCase)) 'summary never writes outside its approved root'
    foreach ($path in @($archiveOld, $archiveFresh, $archiveForbidden, $archiveOtherChannel)) {
        New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
        [System.IO.File]::WriteAllText($path, 'archive fixture')
    }
    [System.IO.File]::SetLastWriteTimeUtc($archiveOld, $now.AddDays(-31))
    [System.IO.File]::SetLastWriteTimeUtc($archiveForbidden, $now.AddDays(-31))
    [System.IO.File]::SetLastWriteTimeUtc($archiveOtherChannel, $now.AddDays(-31))
    [System.IO.File]::SetLastWriteTimeUtc($archiveFresh, $now.AddDays(-1))
    $archiveOutput = & $source -Channel stable -RuntimeRoot $runtimeRoot -NowUtc ($now.AddMinutes(1)) -DiagnosticArchiveRoot $archiveRoot
    Assert-True (-not (Test-Path -LiteralPath $archiveOld)) 'timestamped Stable preservation archive diagnostics expire after 30 days'
    Assert-True (Test-Path -LiteralPath $archiveFresh) 'fresh preservation archive diagnostics remain'
    Assert-True (Test-Path -LiteralPath $archiveForbidden) 'preservation archive config data remains outside the allowlist'
    Assert-True (Test-Path -LiteralPath $archiveOtherChannel) 'Stable cleanup does not scan Release Candidate archive roots'
    Assert-True ($sourceText -match 'desktop-capture' -and $sourceText -match 'beta-window') 'loose desktop/beta-window captures have an exact direct-child scope'
    $betaRuntime = Join-Path $tempRoot 'Hearthstone Script Beta'
    New-Item -ItemType Directory -Path $betaRuntime -Force | Out-Null
    [ordered]@{ releaseChannel = 'beta'; runtimeDirectoryName = 'Hearthstone Script Beta' } | ConvertTo-Json |
        Set-Content -LiteralPath (Join-Path $betaRuntime 'deployment-manifest.json') -Encoding UTF8
    $legacyRoot = Join-Path $tempRoot 'HearthstoneDiagnostics'
    $legacyOldPng = Join-Path $legacyRoot 'Artifacts\Beta\hash\unknown-states\old.png'
    $legacyFreshPng = Join-Path $legacyRoot 'Artifacts\Beta\hash\unknown-states\fresh.png'
    $legacyOldTxt = Join-Path $legacyRoot 'Artifacts\Beta\hash\notes.txt'
    $legacyOldLog = Join-Path $legacyRoot 'Logs\Beta\hash\runtime-log\old.log'
    $legacyManifest = Join-Path $legacyRoot 'migration-verification.csv'
    $legacyZeroPng = Join-Path $legacyRoot 'Artifacts\Beta\hash\mcts-replay\zero-time.png'
    foreach ($path in @($legacyOldPng, $legacyFreshPng, $legacyOldTxt, $legacyOldLog, $legacyManifest, $legacyZeroPng)) {
        New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
        [System.IO.File]::WriteAllText($path, 'legacy fixture')
    }
    foreach ($path in @($legacyOldPng, $legacyOldTxt, $legacyOldLog, $legacyManifest)) {
        [System.IO.File]::SetLastWriteTimeUtc($path, $now.AddDays(-31))
    }
    [System.IO.File]::SetLastWriteTimeUtc($legacyFreshPng, $now.AddDays(-1))
    [System.IO.File]::SetLastWriteTimeUtc($legacyZeroPng, [datetime]::FromFileTimeUtc(0))
    $null = & $source -Channel stable -RuntimeRoot $runtimeRoot -NowUtc ($now.AddMinutes(2)) -LegacyDiagnosticsRoot $legacyRoot
    Assert-True (Test-Path -LiteralPath $legacyOldPng) 'legacy diagnostics cleanup is beta-gated, stable does not scan it'
    $null = & $source -Channel beta -RuntimeRoot $betaRuntime -NowUtc ($now.AddMinutes(2)) -LegacyDiagnosticsRoot $legacyRoot
    Assert-True (-not (Test-Path -LiteralPath $legacyOldPng)) 'expired legacy screenshots expire after 30 days'
    Assert-True (-not (Test-Path -LiteralPath $legacyOldLog)) 'expired legacy logs expire after 30 days'
    Assert-True (Test-Path -LiteralPath $legacyFreshPng) 'fresh legacy screenshots remain'
    Assert-True (Test-Path -LiteralPath $legacyOldTxt) 'legacy scope admits images/logs only, not text/state files'
    Assert-True (Test-Path -LiteralPath $legacyManifest) 'legacy root migration manifests are never scanned'
    Assert-True (Test-Path -LiteralPath $legacyZeroPng) 'implausible zero timestamps fail closed and are retained'
    $longLines = [string[]]@(1..140 | ForEach-Object { 'X' * 2048 })
    [System.IO.File]::WriteAllLines($summaryPath, $longLines, [System.Text.UTF8Encoding]::new($false))
    $null = & $source -Channel stable -RuntimeRoot $runtimeRoot -NowUtc ($now.AddMinutes(1))
    Assert-True ((Get-Item -LiteralPath $summaryPath).Length -lt 262144) 'durable summary rotates at a bounded per-file size'
    Assert-True (@(Get-Content -LiteralPath $summaryPath).Count -le 250) 'durable summary keeps only a bounded line history including root diagnostics'
    if ($LiveTaskSchedulerProbe) {
        $liveSharedRoot = Join-Path $tempRoot 'Hearthstone\Logs'
        $liveSiblingRoot = Join-Path $tempRoot 'Hearthstone\LogsBackup'
        $liveExpired = Join-Path $liveSharedRoot 'Power.log'
        $liveOutside = Join-Path $liveSiblingRoot 'outside.log'
        foreach ($path in @($liveExpired, $liveOutside)) {
            New-Item -ItemType Directory -Path (Split-Path -Parent $path) -Force | Out-Null
            [System.IO.File]::WriteAllText($path, 'disposable task probe')
            [System.IO.File]::SetLastWriteTimeUtc($path, [datetime]::UtcNow.AddDays(-31))
        }
        $probeTaskName = 'CodexProbe.DiagnosticRetention.' + [guid]::NewGuid().ToString('N')
        try {
            $verifyOutput = & $source -Channel stable -RuntimeRoot $runtimeRoot -SharedGameLogRoot $liveSharedRoot `
                -TaskNameOverride $probeTaskName -InstallTask -VerifyTask
            $liveTask = Get-ScheduledTask -TaskName $probeTaskName -ErrorAction Stop
            $livePrincipalSid = ([System.Security.Principal.NTAccount]::new([string]$liveTask.Principal.UserId)).Translate([System.Security.Principal.SecurityIdentifier]).Value
            Assert-True ($livePrincipalSid -eq $userSid) 'actual Scheduler principal (including normalized short username) resolves to the current SID'
            $normalizedUser = [string]$liveTask.Principal.UserId
            if ($userName.Contains('\') -and -not $normalizedUser.Contains('\')) {
                Assert-True ($normalizedUser -ieq $userName.Split('\')[-1]) 'DESKTOP\yzjsh normalization keeps the same username before SID comparison'
            }
            $taskXml = [xml](Export-ScheduledTask -TaskName $probeTaskName -ErrorAction Stop)
            $xmlNamespaces = [System.Xml.XmlNamespaceManager]::new($taskXml.NameTable)
            $xmlNamespaces.AddNamespace('task', 'http://schemas.microsoft.com/windows/2004/02/mit/task')
            $xmlLogonUsers = @($taskXml.SelectNodes('//task:LogonTrigger/task:UserId', $xmlNamespaces) | ForEach-Object { $_.InnerText.Trim() })
            Assert-True ($xmlLogonUsers.Count -eq 1 -and $xmlLogonUsers[0] -eq $userName) 'actual task XML contains exactly the current user logon trigger'
            Assert-True (($verifyOutput -join ' ') -match "principalSid=$userSid.*logonTriggerSid=$userSid") 'production verifier accepts the queried task only after both identities resolve to the current SID'

            $summary = Join-Path (Join-Path $runtimeRoot 'log') ('diagnostic-retention-' + (Get-Date).ToString('yyyyMMdd-HH') + '.log')
            if (Test-Path -LiteralPath $summary) { Remove-Item -LiteralPath $summary -Force }
            Start-ScheduledTask -TaskName $probeTaskName
            for ($attempt = 0; $attempt -lt 40 -and (-not (Test-Path -LiteralPath $summary) -or (Test-Path -LiteralPath $liveExpired)); $attempt++) { Start-Sleep -Milliseconds 500 }
            Assert-True (Test-Path -LiteralPath $summary) 'disposable scheduled cleanup executed and wrote a summary under its isolated runtime'
            Assert-True (-not (Test-Path -LiteralPath $liveExpired)) 'disposable task cleaned only the expired log in its injected shared-root fixture'
            Assert-True (Test-Path -LiteralPath $liveOutside) 'disposable task did not scan the neighboring fixture directory'
            Assert-True ((Get-Content -LiteralPath $summary -Raw) -match 'channel=stable.*deleted=[1-9][0-9]*.*errors=0') ('executed disposable task recorded its isolated deletion; summary=' + (Get-Content -LiteralPath $summary -Raw))
        } finally {
            $probeTask = Get-ScheduledTask -TaskName $probeTaskName -ErrorAction SilentlyContinue
            if ($null -ne $probeTask -and [string]$probeTask.State -eq 'Running') { Stop-ScheduledTask -TaskName $probeTaskName -ErrorAction SilentlyContinue }
            for ($attempt = 0; $attempt -lt 20; $attempt++) {
                $probeTask = Get-ScheduledTask -TaskName $probeTaskName -ErrorAction SilentlyContinue
                if ($null -eq $probeTask -or [string]$probeTask.State -ne 'Running') { break }
                Start-Sleep -Milliseconds 250
            }
            Unregister-ScheduledTask -TaskName $probeTaskName -Confirm:$false -ErrorAction SilentlyContinue
        }
    }

    'Diagnostic retention scheduler and entrypoint tests passed.'
} finally {
    if ($null -ne $lockStream) { $lockStream.Dispose() }
    if ($deniedAclOriginal -and $deniedDirectory -and (Test-Path -LiteralPath $deniedDirectory)) { $restoreAcl = Get-Acl -LiteralPath $deniedDirectory; $restoreAcl.SetSecurityDescriptorBinaryForm($deniedAclOriginal); Set-Acl -LiteralPath $deniedDirectory -AclObject $restoreAcl -ErrorAction SilentlyContinue }
    if (Test-Path -LiteralPath $tempRoot) { Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue }
}
