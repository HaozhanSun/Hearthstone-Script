[CmdletBinding()]
param(
    [ValidateSet('CASUAL', 'WILD')]
    [string]$Mode = 'CASUAL',
    [ValidateSet('ElementalMageMcts', 'PirateWarriorMcts', 'PirateDemonHunterMcts')]
    [string]$Strategy = 'PirateWarriorMcts',
    [string]$RuntimeRoot = $PSScriptRoot,
    [ValidateRange(1, 30)]
    [int]$TimeoutSeconds = 15,
    [switch]$ManualTestLease,
    [ValidateRange(1, 30)]
    [int]$ManualTestLeaseMinutes = 15,
    [switch]$CancelManualTestLease,
    [switch]$ResumeManualTestLease,
    [Alias('Pause')]
    [switch]$PauseManualTestLease,
    [switch]$SetActiveScheduleRuleCasual,
    [string]$SchedulePresetId,
    [int]$ScheduleRuleIndex = -1,
    [string]$ExpectedStartTime,
    [string]$ExpectedEndTime
)

$ErrorActionPreference = 'Stop'
$actionCount = @($ManualTestLease, $CancelManualTestLease, $ResumeManualTestLease, $PauseManualTestLease, $SetActiveScheduleRuleCasual) |
    Where-Object { $_ } | Measure-Object | Select-Object -ExpandProperty Count
if ($actionCount -gt 1) {
    throw 'ManualTestLease, CancelManualTestLease, ResumeManualTestLease, Pause, and SetActiveScheduleRuleCasual are mutually exclusive'
}
if ($SetActiveScheduleRuleCasual) {
    if ([string]::IsNullOrWhiteSpace($SchedulePresetId) -or $SchedulePresetId -notmatch '^[A-Za-z0-9_-]{1,80}$' -or
        $ScheduleRuleIndex -lt 0 -or $ExpectedStartTime -notmatch '^(?:[01]\d|2[0-3]):[0-5]\d$' -or
        $ExpectedEndTime -notmatch '^(?:[01]\d|2[0-3]):[0-5]\d$' -or $ManualTestLease) {
        throw 'SetActiveScheduleRuleCasual requires a preset ID, zero-based rule index, expected start/end, and no lease'
    }
} elseif ($PSBoundParameters.ContainsKey('SchedulePresetId') -or $PSBoundParameters.ContainsKey('ScheduleRuleIndex') -or
    $PSBoundParameters.ContainsKey('ExpectedStartTime') -or $PSBoundParameters.ContainsKey('ExpectedEndTime')) {
    throw 'Schedule rule identity fields require SetActiveScheduleRuleCasual'
}
$root = [System.IO.Path]::GetFullPath($RuntimeRoot).TrimEnd('\')
$manifestPath = Join-Path $root 'deployment-manifest.json'
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    throw "Beta deployment manifest is missing: $manifestPath"
}
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
if ([string]$manifest.releaseChannel -cne 'beta' -or
    [string]$manifest.runtimeDirectoryName -cne 'Hearthstone Script Beta' -or
    [string]::IsNullOrWhiteSpace([string]$manifest.deploymentId)) {
    throw 'Refusing selector request for a non-Beta or incomplete runtime manifest'
}

$strategyIds = @{
    ElementalMageMcts = 'e71234fa-12-elemental-mage-mcts-v1-2-9b1f-4d29-8f4f'
    PirateWarriorMcts = 'e71234fa-8-pirate-warrior-mcts-9b1f-4d29-8f4f'
    PirateDemonHunterMcts = 'e71234fa-7-pirate-demon-hunter-mcts-global-plan-2f0f-4d4d-a5cf'
}
$strategyId = [string]$strategyIds[$Strategy]
if ([string]::IsNullOrWhiteSpace($strategyId)) { throw "Unknown allowlisted strategy: $Strategy" }

# The running JAR is the authority for version, channel, artifact ID and
# build timestamp. The manifest must agree, so a request cannot target an old
# JAR merely by copying a current-looking request file into the runtime root.
Add-Type -AssemblyName System.IO.Compression.FileSystem
$jarPath = Join-Path $root ([string]$manifest.appJar)
if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) { throw "Beta app JAR is missing: $jarPath" }
$zip = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
try {
    $entry = $zip.GetEntry('build.info')
    if ($null -eq $entry) { throw "build.info is missing from $jarPath" }
    $reader = [System.IO.StreamReader]::new($entry.Open())
    try { $buildInfoText = $reader.ReadToEnd() } finally { $reader.Dispose() }
} finally { $zip.Dispose() }
$buildInfo = @{}
foreach ($line in ($buildInfoText -split "`r?`n")) {
    if ($line -match '^([^=]+)=(.*)$') { $buildInfo[$Matches[1]] = $Matches[2] }
}
foreach ($key in @('version', 'buildTimestampPacific', 'artifactId', 'channel')) {
    if ([string]::IsNullOrWhiteSpace([string]$buildInfo[$key])) { throw "build.info is missing $key" }
}
if ([string]$buildInfo.channel -cne 'beta' -or
    [string]$buildInfo.channel -cne [string]$manifest.releaseChannel -or
    [string]$buildInfo.buildTimestampPacific -cne [string]$manifest.buildTimestampPacific) {
    throw 'Manifest and embedded build.info identity do not match'
}

$requestId = [guid]::NewGuid().ToString('N')
$operation = if ($CancelManualTestLease) {
    'CANCEL_MANUAL_TEST_LEASE'
} elseif ($ResumeManualTestLease) {
    'RESUME_MANUAL_TEST'
} elseif ($PauseManualTestLease) {
    'PAUSE_MANUAL_TEST'
} elseif ($SetActiveScheduleRuleCasual) {
    'SET_ACTIVE_SCHEDULE_RULE_CASUAL'
} else {
    'SELECT'
}
$requestMode = if ($CancelManualTestLease) { '' } else { $Mode }
$requestStrategyId = if ($CancelManualTestLease) { '' } else { $strategyId }
$manualLeaseExpiry = if ($ManualTestLease) {
    [DateTimeOffset]::UtcNow.AddMinutes($ManualTestLeaseMinutes).ToUnixTimeMilliseconds()
} else { '' }
if ($CancelManualTestLease -and $ManualTestLease) {
    throw 'CancelManualTestLease cannot create a new manual lease'
}
$requestPath = Join-Path $root 'beta-selector.request'
$responsePath = Join-Path $root 'beta-selector.response'
$lockPath = Join-Path $root 'beta-selector.lock'
$temporaryPath = Join-Path $root ".beta-selector.request.$requestId.tmp"
if (Test-Path -LiteralPath $requestPath -PathType Leaf) {
    throw "Beta selector request slot is occupied: $requestPath"
}
$lockStream = $null
try {
    # OpenOrCreate plus FileShare.None is an OS-level single-flight lock. A
    # stale lock file left by a terminated PowerShell process is recoverable;
    # a live concurrent caller still fails at the open operation.
    $lockStream = [System.IO.File]::Open($lockPath, [System.IO.FileMode]::OpenOrCreate, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    # Recheck after acquiring the lock. The fast check above is only a
    # friendly early failure; it cannot protect the request slot from a
    # concurrent caller that observed the same empty slot.
    if (Test-Path -LiteralPath $requestPath -PathType Leaf) {
        throw "Beta selector request slot is occupied: $requestPath"
    }
    Remove-Item -LiteralPath $responsePath -Force -ErrorAction SilentlyContinue
    $request = @(
        'schema=2'
        "requestId=$requestId"
        "channel=$([string]$buildInfo.channel)"
        "version=$([string]$buildInfo.version)"
        "buildTimestampPacific=$([string]$buildInfo.buildTimestampPacific)"
        "artifactId=$([string]$buildInfo.artifactId)"
        "deploymentId=$([string]$manifest.deploymentId)"
        "runMode=$requestMode"
        "strategyId=$requestStrategyId"
        "expiresAtEpochMs=$([DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds).ToUnixTimeMilliseconds())"
        "operation=$operation"
        "manualTestLeaseExpiresAtEpochMs=$manualLeaseExpiry"
        "schedulePresetId=$(if ($SetActiveScheduleRuleCasual) { $SchedulePresetId } else { '' })"
        "scheduleRuleIndex=$(if ($SetActiveScheduleRuleCasual) { $ScheduleRuleIndex } else { '' })"
        "expectedScheduleStartTime=$(if ($SetActiveScheduleRuleCasual) { $ExpectedStartTime } else { '' })"
        "expectedScheduleEndTime=$(if ($SetActiveScheduleRuleCasual) { $ExpectedEndTime } else { '' })"
        "expectedScheduleRunMode=$(if ($SetActiveScheduleRuleCasual) { 'WILD' } else { '' })"
    ) -join "`n"
    $utf8NoBom = [System.Text.UTF8Encoding]::new($false)
    [System.IO.File]::WriteAllText($temporaryPath, $request + "`n", $utf8NoBom)
    Move-Item -LiteralPath $temporaryPath -Destination $requestPath -Force

    $deadline = [DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTimeOffset]::UtcNow -lt $deadline) {
        if (Test-Path -LiteralPath $responsePath -PathType Leaf) {
            $fields = @{}
            foreach ($line in (Get-Content -LiteralPath $responsePath)) {
                $separator = $line.IndexOf('=')
                if ($separator -gt 0) { $fields[$line.Substring(0, $separator)] = $line.Substring($separator + 1) }
            }
            if ([string]$fields.requestId -ceq $requestId) {
                if ([string]$fields.accepted -ine 'true') {
                    throw "Beta selector rejected: $([string]$fields.reason)"
                }
                $identityMismatch = [string]$fields.channel -cne 'beta' -or
                    [string]$fields.version -cne [string]$buildInfo.version -or
                    [string]$fields.buildTimestampPacific -cne [string]$buildInfo.buildTimestampPacific -or
                    [string]$fields.artifactId -cne [string]$buildInfo.artifactId -or
                    [string]$fields.deploymentId -cne [string]$manifest.deploymentId
                $selectionMismatch = (-not $CancelManualTestLease) -and (-not $SetActiveScheduleRuleCasual) -and (
                    [string]$fields.runMode -cne $Mode -or
                    [string]$fields.strategyId -cne $strategyId -or
                    [string]$fields.state -cne 'USER_DEFAULT')
                $scheduleMismatch = $SetActiveScheduleRuleCasual -and (
                    [string]$fields.schedulePresetId -cne $SchedulePresetId -or
                    [int]$fields.scheduleRuleIndex -ne $ScheduleRuleIndex -or
                    [string]$fields.scheduleRuleRunMode -cne 'CASUAL' -or
                    [string]$fields.scheduleRuleStartTime -cne $ExpectedStartTime -or
                    [string]$fields.scheduleRuleEndTime -cne $ExpectedEndTime -or
                    [string]$fields.scheduleRuleStrategyId -cne $strategyId)
                $leaseMismatch = $ManualTestLease -and (
                    [string]$fields.manualTestLeaseState -cne 'ACTIVE' -or
                    [long]$fields.manualTestLeaseExpiresAtEpochMs -ne [long]$manualLeaseExpiry)
                $resumeMismatch = ($ResumeManualTestLease -or $PauseManualTestLease) -and (
                    [string]$fields.manualTestLeaseState -cne 'ACTIVE' -or
                    [string]$fields.manualTestLeaseExpiresAtEpochMs -eq '' )
                $cancelMismatch = $CancelManualTestLease -and [string]$fields.manualTestLeaseState -cne 'NONE'
                $normalMismatch = (-not $ManualTestLease) -and (-not $CancelManualTestLease) -and
                    (-not $ResumeManualTestLease) -and (-not $PauseManualTestLease) -and
                    [string]$fields.manualTestLeaseState -cne 'NONE'
                if ($identityMismatch -or $selectionMismatch -or $scheduleMismatch -or $leaseMismatch -or $resumeMismatch -or $cancelMismatch -or $normalMismatch) {
                    throw 'Beta selector acknowledgement failed identity/readback validation'
                }
                [pscustomobject]@{
                    RequestId = $requestId
                    Accepted = $true
                    Operation = $operation
                    SchedulePresetId = [string]$fields.schedulePresetId
                    ScheduleRuleIndex = [string]$fields.scheduleRuleIndex
                    ScheduleRuleRunMode = [string]$fields.scheduleRuleRunMode
                    ScheduleRuleStartTime = [string]$fields.scheduleRuleStartTime
                    ScheduleRuleEndTime = [string]$fields.scheduleRuleEndTime
                    ScheduleRuleStrategyId = [string]$fields.scheduleRuleStrategyId
                    Mode = [string]$fields.runMode
                    Strategy = $Strategy
                    StrategyId = [string]$fields.strategyId
                    State = [string]$fields.state
                    Paused = [string]$fields.paused
                    ManualTestLeaseState = [string]$fields.manualTestLeaseState
                    ManualTestLeaseExpiresAtEpochMs = [string]$fields.manualTestLeaseExpiresAtEpochMs
                    DeploymentId = [string]$fields.deploymentId
                } | Format-List
                return
            }
        }
        Start-Sleep -Milliseconds 100
    }
    throw "Timed out waiting for Beta selector acknowledgement: $responsePath"
} finally {
    if ($null -ne $lockStream) { $lockStream.Dispose() }
    Remove-Item -LiteralPath $temporaryPath -Force -ErrorAction SilentlyContinue
}
