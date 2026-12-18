[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('GetState','Start','Pause','Select','SaveDefaultDeck','SetAutoStart','SetDebugRun','SetScheduleRule','SetSchedulePriority','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog')][string]$Operation,
    [Parameter(Mandatory)][ValidateRange(1,2147483647)][int]$ProcessId,
    [Parameter(Mandatory)][string]$DeploymentId,
    [string]$ExpectedStateToken = '',
    [ValidateSet('CASUAL','WILD')][string]$RunMode = '',
    [string]$StrategyId = '',
    [ValidateRange(1,9)][int]$DeckSlot = 0,
    [ValidateSet('','true','false')][string]$Enabled = '',
    [ValidateRange(1,30)][int]$Minutes = 0,
    [string]$PresetId = '',
    [ValidateRange(0,31)][int]$RuleIndex = -1,
    [ValidatePattern('^(|(?:[01]\d|2[0-3]):[0-5]\d)$')][string]$StartTime = '',
    [ValidatePattern('^(|(?:[01]\d|2[0-3]):[0-5]\d)$')][string]$EndTime = '',
    [string]$ExpectedRuleToken = '',
    [switch]$Confirm,
    [string]$RuntimeRoot = $PSScriptRoot,
    [ValidateRange(1,30)][int]$TimeoutSeconds = 10
)
$ErrorActionPreference = 'Stop'
$root = [System.IO.Path]::GetFullPath($RuntimeRoot).TrimEnd('\')
$manifestPath = Join-Path $root 'deployment-manifest.json'
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) { throw 'Beta manifest unavailable.' }
$manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
if ([string]$manifest.releaseChannel -cne 'beta' -or [string]$manifest.runtimeDirectoryName -cne 'Hearthstone Script Beta' -or [string]$manifest.deploymentId -cne $DeploymentId) { throw 'Beta deployment identity mismatch.' }
$jarPath = [System.IO.Path]::GetFullPath((Join-Path $root ([string]$manifest.appJar)))
if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) { throw 'Manifest-selected Beta JAR unavailable.' }
$jarHash = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($jarHash -cne ([string]$manifest.appJarSha256).ToLowerInvariant()) { throw 'manifest-app-hash-mismatch' }
$zip = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
try {
    $entry = $zip.GetEntry('build.info'); if ($null -eq $entry) { throw 'Embedded build.info missing.' }
    $reader = [System.IO.StreamReader]::new($entry.Open())
    try { $build = @{}; foreach ($line in ($reader.ReadToEnd() -split "`r?`n")) { if ($line -match '^([^=]+)=(.*)$') { $build[$Matches[1]] = $Matches[2] } } }
    finally { $reader.Dispose() }
} finally { $zip.Dispose() }
if ([string]$build.channel -cne 'beta' -or [string]::IsNullOrWhiteSpace([string]$build.version) -or [string]::IsNullOrWhiteSpace([string]$build.artifactId) -or [string]$build.buildTimestampPacific -cne [string]$manifest.buildTimestampPacific) { throw 'Embedded Beta BuildInfo mismatch.' }
$process = Get-CimInstance Win32_Process -Filter "ProcessId = $ProcessId" -ErrorAction SilentlyContinue
if ($null -eq $process -or [string]$process.Name -notin @('java.exe','javaw.exe')) { throw 'Requested PID is not a live Java Beta process.' }
$requestId = [guid]::NewGuid().ToString('N')
$requestPath = Join-Path $root 'beta-control.request'; $responsePath = Join-Path $root 'beta-control.response'; $lockPath = Join-Path $root 'beta-control.lock'
if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'Beta control request slot is busy.' }
$op = @{ GetState='GET_STATE'; Start='START'; Pause='PAUSE'; Select='SELECT'; SaveDefaultDeck='SAVE_DEFAULT_DECK'; SetAutoStart='SET_AUTO_START'; SetDebugRun='SET_DEBUG_RUN'; SetScheduleRule='SET_SCHEDULE_RULE'; SetSchedulePriority='SET_SCHEDULE_PRIORITY'; ShowLog='SHOW_LOG'; HideLog='HIDE_LOG'; OpenSettings='OPEN_SETTINGS'; OpenStatistics='OPEN_STATISTICS'; OpenTimeSettings='OPEN_TIME_SETTINGS'; Resume='RESUME'; CheckUpdate='CHECK_UPDATE'; ResetStats='RESET_STATS'; OpenVersion='OPEN_VERSION'; ClearLog='CLEAR_LOG' }[$Operation]
if ($Operation -in @('Select','SaveDefaultDeck','SetScheduleRule') -and [string]::IsNullOrWhiteSpace($StrategyId) -and $Operation -ne 'SetScheduleRule') { throw "$Operation requires -StrategyId." }
if ($Operation -eq 'SetDebugRun' -and $Enabled -eq 'true' -and $Minutes -le 0) { throw 'Enabling Debug Run requires bounded -Minutes 1..30.' }
if ($Operation -eq 'SetScheduleRule' -and ($RuleIndex -lt 0 -or [string]::IsNullOrWhiteSpace($PresetId) -or [string]::IsNullOrWhiteSpace($ExpectedRuleToken))) { throw 'SetScheduleRule requires preset, rule index, and expected CAS token.' }
if ($Operation -in @('Resume','CheckUpdate','ResetStats') -and [string]::IsNullOrWhiteSpace($ExpectedStateToken)) { throw "$Operation requires -ExpectedStateToken from GetState." }
if ($Operation -eq 'ResetStats' -and -not $Confirm) { throw 'ResetStats requires -Confirm.' }
if ($Operation -eq 'SaveDefaultDeck' -and $DeckSlot -le 0) { throw 'SaveDefaultDeck requires -DeckSlot 1..9.' }
$enabledField = if ($Operation -eq 'ResetStats') { if ($Confirm) { 'true' } else { 'false' } } elseif ($Enabled) { $Enabled } else { '' }; $minutesField = if ($Minutes -gt 0) { $Minutes } else { '' }; $slotField = if ($DeckSlot -gt 0) { $DeckSlot } else { '' }; $ruleField = if ($RuleIndex -ge 0) { $RuleIndex } else { '' }
$request = @("schema=1", "requestId=$requestId", "channel=beta", "version=$([string]$build.version)", "buildTimestampPacific=$([string]$build.buildTimestampPacific)", "artifactId=$([string]$build.artifactId)", "deploymentId=$DeploymentId", "appJarSha256=$jarHash", "processId=$ProcessId", "expiresAtEpochMs=$([DateTimeOffset]::UtcNow.AddSeconds([Math]::Min($TimeoutSeconds,30)).ToUnixTimeMilliseconds())", "operation=$op", "expectedStateToken=$ExpectedStateToken", "runMode=$RunMode", "strategyId=$StrategyId", "deckSlot=$slotField", "enabled=$enabledField", "minutes=$minutesField", "presetId=$PresetId", "ruleIndex=$ruleField", "startTime=$StartTime", "endTime=$EndTime", "expectedRuleToken=$ExpectedRuleToken") -join "`n"
$lock = $null
try {
    $lock = [System.IO.File]::Open($lockPath,[System.IO.FileMode]::OpenOrCreate,[System.IO.FileAccess]::ReadWrite,[System.IO.FileShare]::None)
    if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'Beta control request slot became busy.' }
    Remove-Item -LiteralPath $responsePath -Force -ErrorAction SilentlyContinue
    $temp = Join-Path $root ".beta-control.request.$requestId.tmp"
    [System.IO.File]::WriteAllText($temp,$request+"`n",[System.Text.UTF8Encoding]::new($false))
    [System.IO.File]::Move($temp, $requestPath)
} finally { if ($null -ne $lock) { $lock.Dispose() } }
$deadline = [DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds); $response = $null
while ([DateTimeOffset]::UtcNow -lt $deadline) {
    if (Test-Path -LiteralPath $responsePath -PathType Leaf) {
        $fields = @{}; foreach ($line in (Get-Content -LiteralPath $responsePath)) { $i=$line.IndexOf('='); if ($i -gt 0) { $fields[$line.Substring(0,$i)]=$line.Substring($i+1) } }
        if ([string]$fields.requestId -ceq $requestId) { $response=$fields; break }
    }
    Start-Sleep -Milliseconds 100
}
if ($null -eq $response) { throw "Beta control timed out; PID $ProcessId did not acknowledge request." }
if ([string]$response.processId -and [int64]$response.processId -ne $ProcessId) { throw 'Beta response PID mismatch.' }
if ([string]$response.deploymentId -cne $DeploymentId -or [string]$response.appJarSha256 -cne $jarHash) { throw 'Beta response artifact identity mismatch.' }
if ([string]$response.accepted -cne 'true') { throw "Beta control rejected ${Operation}: $([string]$response.reason)" }
$response | ConvertTo-Json -Compress | Write-Output
