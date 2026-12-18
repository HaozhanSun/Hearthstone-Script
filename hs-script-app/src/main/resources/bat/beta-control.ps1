[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('GetState','Start','Pause','Select','SaveDefaultDeck','SetAutoStart','SetDebugRun','SetScheduleRule','SetSchedulePriority','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetList','TimePresetCreate','TimePresetUpdate','TimePresetDelete','TimeRuleList','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete')][string]$Operation,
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
    [ValidateSet('','INIT_SETTINGS','ADVANCED_SETTINGS','PLUGIN_SETTINGS','STRATEGY_SETTINGS','CARD_GROUP_SETTINGS','DEVELOPER_SETTINGS','ABOUT')][string]$SettingsTab = '',
    [string]$ConfigKey = '',
    [string]$ConfigValue = '',
    [string]$PresetName = '',
    [string]$CopyFromPresetId = '',
    [ValidateRange(-1,86400)][int]$JitterSeconds = -1,
    [ValidatePattern('^(|[1-9](,[1-9])*)$')][string]$DeckPos = '',
    [ValidateRange(-1,6)][int]$DayIndex = -1,
    [ValidatePattern('^(|\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d)$')][string]$StatsStart = '',
    [ValidatePattern('^(|\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d)$')][string]$StatsEnd = '',
    [string]$StatsStrategyId = '',
    [ValidateSet('','STANDARD','WILD','CASUAL','PRACTICE','CLASSIC','TWIST','BACON')][string]$StatsRunMode = '',
    [ValidateSet('','true','false')][string]$StatsNonSurrenderOnly = '',
    [ValidateSet('','true','false')][string]$StatsKnownSurrenderOnly = '',
    [ValidateSet('','true','false')][string]$StatsExcludePractice = '',
    [ValidateSet('','true','false')][string]$StatsResult = '',
    [string]$ParamsJsonB64 = '',
    [ValidateSet('','summary','filter','both')][string]$StatsMode = '',
    [ValidateRange(-1,31)][int]$CopyFromRuleIndex = -1,
    [ValidateSet('','true','false')][string]$ClearWeekdays = '',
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
$op = @{ GetState='GET_STATE'; Start='START'; Pause='PAUSE'; Select='SELECT'; SaveDefaultDeck='SAVE_DEFAULT_DECK'; SetAutoStart='SET_AUTO_START'; SetDebugRun='SET_DEBUG_RUN'; SetScheduleRule='SET_SCHEDULE_RULE'; SetSchedulePriority='SET_SCHEDULE_PRIORITY'; ShowLog='SHOW_LOG'; HideLog='HIDE_LOG'; OpenSettings='OPEN_SETTINGS'; OpenStatistics='OPEN_STATISTICS'; OpenTimeSettings='OPEN_TIME_SETTINGS'; Resume='RESUME'; CheckUpdate='CHECK_UPDATE'; ResetStats='RESET_STATS'; OpenVersion='OPEN_VERSION'; ClearLog='CLEAR_LOG'; OpenSettingsTab='OPEN_SETTINGS_TAB'; GetConfig='GET_CONFIG'; SetConfig='SET_CONFIG'; Statistics='STATISTICS'; TimePresetList='TIME_PRESET_LIST'; TimePresetCreate='TIME_PRESET_CREATE'; TimePresetUpdate='TIME_PRESET_UPDATE'; TimePresetDelete='TIME_PRESET_DELETE'; TimeRuleList='TIME_RULE_LIST'; TimeRuleCreate='TIME_RULE_CREATE'; TimeRuleUpdate='TIME_RULE_UPDATE'; TimeRuleDelete='TIME_RULE_DELETE' }[$Operation]
if ($Operation -in @('Select','SaveDefaultDeck','SetScheduleRule') -and [string]::IsNullOrWhiteSpace($StrategyId) -and $Operation -ne 'SetScheduleRule') { throw "$Operation requires -StrategyId." }
if ($Operation -eq 'SetDebugRun' -and $Enabled -eq 'true' -and $Minutes -le 0) { throw 'Enabling Debug Run requires bounded -Minutes 1..30.' }
if ($Operation -eq 'SetScheduleRule' -and ($RuleIndex -lt 0 -or [string]::IsNullOrWhiteSpace($PresetId) -or [string]::IsNullOrWhiteSpace($ExpectedRuleToken))) { throw 'SetScheduleRule requires preset, rule index, and expected CAS token.' }
if ($Operation -in @('Resume','CheckUpdate','ResetStats') -and [string]::IsNullOrWhiteSpace($ExpectedStateToken)) { throw "$Operation requires -ExpectedStateToken from GetState." }
if ($Operation -eq 'ResetStats' -and -not $Confirm) { throw 'ResetStats requires -Confirm.' }
if ($Operation -eq 'SaveDefaultDeck' -and $DeckSlot -le 0) { throw 'SaveDefaultDeck requires -DeckSlot 1..9.' }
$genericOps = @('Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetList','TimePresetCreate','TimePresetUpdate','TimePresetDelete','TimeRuleList','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete')
if ($ParamsJsonB64 -and $ParamsJsonB64 -notmatch '^[A-Za-z0-9+/=]+$') { throw 'ParamsJsonB64 must be base64 JSON.' }
if (-not $ParamsJsonB64) {
    if ($Operation -eq 'OpenSettingsTab' -and [string]::IsNullOrWhiteSpace($SettingsTab)) { throw 'OpenSettingsTab requires -SettingsTab (or -ParamsJsonB64).' }
    if ($Operation -eq 'SetConfig' -and ([string]::IsNullOrWhiteSpace($ConfigKey) -or [string]::IsNullOrWhiteSpace($ConfigValue))) { throw 'SetConfig requires -ConfigKey and -ConfigValue (tier-1 allowlist only).' }
    if ($Operation -eq 'Statistics' -and ([string]::IsNullOrWhiteSpace($StatsStart) -or [string]::IsNullOrWhiteSpace($StatsEnd))) { throw 'Statistics requires -StatsStart and -StatsEnd (yyyy-MM-ddTHH:mm, end exclusive).' }
    if ($Operation -eq 'TimePresetCreate' -and [string]::IsNullOrWhiteSpace($PresetName)) { throw 'TimePresetCreate requires -PresetName.' }
    if ($Operation -in @('TimePresetDelete','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete') -and [string]::IsNullOrWhiteSpace($PresetId)) { throw "$Operation requires -PresetId." }
    if ($Operation -eq 'TimePresetUpdate' -and $DayIndex -lt 0 -and [string]::IsNullOrWhiteSpace($PresetId)) { throw 'TimePresetUpdate requires -PresetId, or -DayIndex 0..6 for weekday assignment (omit -PresetId to clear).' }
    if ($Operation -in @('TimeRuleUpdate','TimeRuleDelete') -and ($RuleIndex -lt 0 -or [string]::IsNullOrWhiteSpace($ExpectedRuleToken))) { throw "$Operation requires -RuleIndex and -ExpectedRuleToken (CAS)." }
    if ($Operation -eq 'TimeRuleCreate' -and $CopyFromRuleIndex -ge 0 -and [string]::IsNullOrWhiteSpace($ExpectedRuleToken)) { throw 'TimeRuleCreate copy form requires -ExpectedRuleToken (CAS).' }
    # Build the group-C paramsJsonB64 payload from the typed parameters.
    $params = [ordered]@{}
    if ($SettingsTab) { $params.tab = $SettingsTab }
    if ($ConfigKey) { $params.key = $ConfigKey }
    if ($ConfigValue) { $params.value = $ConfigValue }
    if ($PresetName) { $params.name = $PresetName }
    if ($PresetId) { $params.presetId = $PresetId }
    if ($CopyFromPresetId) { $params.copyFromPresetId = $CopyFromPresetId }
    if ($JitterSeconds -ge 0) { $params.jitterSeconds = $JitterSeconds }
    if ($RuleIndex -ge 0) { $params.ruleIndex = $RuleIndex }
    if ($CopyFromRuleIndex -ge 0) { $params.copyFromRuleIndex = $CopyFromRuleIndex }
    if ($ExpectedRuleToken) { $params.expectedRuleToken = $ExpectedRuleToken }
    if ($StartTime) { $params.startTime = $StartTime }
    if ($EndTime) { $params.endTime = $EndTime }
    if ($RunMode) { $params.runMode = $RunMode }
    if ($StrategyId) { $params.strategyId = $StrategyId }
    if ($Enabled) { $params.enabled = [bool]::Parse($Enabled) }
    if ($DeckPos) { $params.deckPos = $DeckPos }
    if ($DayIndex -ge 0) { $params.dayIndex = $DayIndex }
    if ($ClearWeekdays) { $params.clearWeekdays = [bool]::Parse($ClearWeekdays) }
    if ($StatsMode) { $params.mode = $StatsMode }
    if ($StatsStart) { $params.statsStart = $StatsStart }
    if ($StatsEnd) { $params.statsEnd = $StatsEnd }
    if ($StatsStrategyId) { $params.statsStrategyId = $StatsStrategyId }
    if ($StatsRunMode) { $params.statsRunMode = $StatsRunMode }
    if ($StatsNonSurrenderOnly) { $params.nonSurrenderOnly = [bool]::Parse($StatsNonSurrenderOnly) }
    if ($StatsKnownSurrenderOnly) { $params.knownSurrenderOnly = [bool]::Parse($StatsKnownSurrenderOnly) }
    if ($StatsExcludePractice) { $params.excludePractice = [bool]::Parse($StatsExcludePractice) }
    if ($StatsResult) { $params.result = $StatsResult }
    if ($Operation -in $genericOps) {
        $paramsJson = $params | ConvertTo-Json -Compress
        $ParamsJsonB64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($paramsJson))
    }
}
$enabledField = if ($Operation -eq 'ResetStats') { if ($Confirm) { 'true' } else { 'false' } } elseif ($Enabled) { $Enabled } else { '' }; $minutesField = if ($Minutes -gt 0) { $Minutes } else { '' }; $slotField = if ($DeckSlot -gt 0) { $DeckSlot } else { '' }; $ruleField = if ($RuleIndex -ge 0) { $RuleIndex } else { '' }
$request = @("schema=2", "requestId=$requestId", "channel=beta", "version=$([string]$build.version)", "buildTimestampPacific=$([string]$build.buildTimestampPacific)", "artifactId=$([string]$build.artifactId)", "deploymentId=$DeploymentId", "appJarSha256=$jarHash", "processId=$ProcessId", "expiresAtEpochMs=$([DateTimeOffset]::UtcNow.AddSeconds([Math]::Min($TimeoutSeconds,30)).ToUnixTimeMilliseconds())", "operation=$op", "expectedStateToken=$ExpectedStateToken", "runMode=$RunMode", "strategyId=$StrategyId", "deckSlot=$slotField", "enabled=$enabledField", "minutes=$minutesField", "presetId=$PresetId", "ruleIndex=$ruleField", "startTime=$StartTime", "endTime=$EndTime", "expectedRuleToken=$ExpectedRuleToken", "paramsJsonB64=$ParamsJsonB64") -join "`n"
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
