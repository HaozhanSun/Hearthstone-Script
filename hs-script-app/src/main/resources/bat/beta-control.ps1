[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('GetState','Start','Pause','Select','SaveDefaultDeck','SetAutoStart','SetDebugRun','SetScheduleRule','SetSchedulePriority','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetList','TimePresetCreate','TimePresetUpdate','TimePresetDelete','TimeRuleList','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete','StatsSnapshot','RestoreStats','UpdateStatus','DownloadUpdate','LaunchGame','LaunchPlatform','InjectGame','InjectStatus','CardGroupList','CardGroupGet','CardGroupCreate','CardGroupUpdate','CardGroupDelete','CardGroupCopy','CardGroupImport','CardGroupExport','PluginList','PluginSetEnabled','PluginControlList','PluginControlInvoke')][string]$Operation,
    [ValidateSet('stable','beta','release-candidate','rc')][string]$Channel = 'beta',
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
    [string]$GroupName = '',
    [string]$NewGroupName = '',
    [string]$PluginId = '',
    [ValidateRange(-1,255)][int]$ControlIndex = -1,
    [ValidateSet('','true','false')][string]$ControlValue = '',
    [string]$CardsJson = '',
    [string]$BackupJsonB64 = '',
    [ValidateSet('','true','false')][string]$Overwrite = '',
    [string]$RuntimeRoot = $PSScriptRoot,
    [ValidateRange(1,30)][int]$TimeoutSeconds = 10
)
$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'channel-bridge.psm1') -Force
$identity = Assert-HsChannelIdentity -Channel $Channel -RuntimeRoot $RuntimeRoot -DeploymentId $DeploymentId
$root = $identity.RuntimeRoot; $manifest = $identity.Manifest; $build = $identity.BuildInfo; $jarHash = $identity.JarHash
$Channel = $identity.Channel
if ($Operation -eq 'SetDebugRun' -and $Channel -cne 'beta') { throw 'SetDebugRun is Beta-only.' }
$null = Assert-HsPidMarker -Identity $identity -ProcessId $ProcessId
$requestId = [guid]::NewGuid().ToString('N')
$requestPath = Join-Path $root 'beta-control.request'; $responsePath = Join-Path $root 'beta-control.response'; $lockPath = Join-Path $root 'beta-control.lock'
if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'Control request slot is busy.' }
$op = @{ GetState='GET_STATE'; Start='START'; Pause='PAUSE'; Select='SELECT'; SaveDefaultDeck='SAVE_DEFAULT_DECK'; SetAutoStart='SET_AUTO_START'; SetDebugRun='SET_DEBUG_RUN'; SetScheduleRule='SET_SCHEDULE_RULE'; SetSchedulePriority='SET_SCHEDULE_PRIORITY'; ShowLog='SHOW_LOG'; HideLog='HIDE_LOG'; OpenSettings='OPEN_SETTINGS'; OpenStatistics='OPEN_STATISTICS'; OpenTimeSettings='OPEN_TIME_SETTINGS'; Resume='RESUME'; CheckUpdate='CHECK_UPDATE'; ResetStats='RESET_STATS'; OpenVersion='OPEN_VERSION'; ClearLog='CLEAR_LOG'; OpenSettingsTab='OPEN_SETTINGS_TAB'; GetConfig='GET_CONFIG'; SetConfig='SET_CONFIG'; Statistics='STATISTICS'; TimePresetList='TIME_PRESET_LIST'; TimePresetCreate='TIME_PRESET_CREATE'; TimePresetUpdate='TIME_PRESET_UPDATE'; TimePresetDelete='TIME_PRESET_DELETE'; TimeRuleList='TIME_RULE_LIST'; TimeRuleCreate='TIME_RULE_CREATE'; TimeRuleUpdate='TIME_RULE_UPDATE'; TimeRuleDelete='TIME_RULE_DELETE'; StatsSnapshot='STATS_SNAPSHOT'; RestoreStats='RESTORE_STATS'; UpdateStatus='UPDATE_STATUS'; DownloadUpdate='DOWNLOAD_UPDATE'; LaunchGame='LAUNCH_GAME'; LaunchPlatform='LAUNCH_PLATFORM'; InjectGame='INJECT_GAME'; InjectStatus='INJECT_STATUS'; CardGroupList='CARD_GROUP_LIST'; CardGroupGet='CARD_GROUP_GET'; CardGroupCreate='CARD_GROUP_CREATE'; CardGroupUpdate='CARD_GROUP_UPDATE'; CardGroupDelete='CARD_GROUP_DELETE'; CardGroupCopy='CARD_GROUP_COPY'; CardGroupImport='CARD_GROUP_IMPORT'; CardGroupExport='CARD_GROUP_EXPORT'; PluginList='PLUGIN_LIST'; PluginSetEnabled='PLUGIN_SET_ENABLED'; PluginControlList='PLUGIN_CONTROL_LIST'; PluginControlInvoke='PLUGIN_CONTROL_INVOKE' }[$Operation]
if ($Operation -in @('Select','SaveDefaultDeck','SetScheduleRule') -and [string]::IsNullOrWhiteSpace($StrategyId) -and $Operation -ne 'SetScheduleRule') { throw "$Operation requires -StrategyId." }
if ($Operation -eq 'SetDebugRun' -and $Enabled -eq 'true' -and $Minutes -le 0) { throw 'Enabling Debug Run requires bounded -Minutes 1..30.' }
if ($Operation -eq 'SetScheduleRule' -and ($RuleIndex -lt 0 -or [string]::IsNullOrWhiteSpace($PresetId) -or [string]::IsNullOrWhiteSpace($ExpectedRuleToken) -or [string]::IsNullOrWhiteSpace($RunMode) -or [string]::IsNullOrWhiteSpace($StrategyId) -or [string]::IsNullOrWhiteSpace($StartTime) -or [string]::IsNullOrWhiteSpace($EndTime) -or [string]::IsNullOrWhiteSpace($Enabled))) { throw 'SetScheduleRule requires the FULL rule from one GetState snapshot: preset, rule index, CAS token, runMode, strategyId, startTime, endTime, enabled (partial rules rejected).' }
$confirmOps = @('ResetStats','RestoreStats','DownloadUpdate','LaunchGame','LaunchPlatform','InjectGame','CardGroupUpdate','CardGroupDelete','CardGroupImport','PluginSetEnabled','PluginControlInvoke')
if ($Operation -in $confirmOps -and -not $Confirm) { throw "$Operation requires -Confirm (destructive/fenced operation)." }
if ($Operation -eq 'SaveDefaultDeck' -and $DeckSlot -le 0) { throw 'SaveDefaultDeck requires -DeckSlot 1..9.' }
$safeUiOps = @('GetState','Pause','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','Statistics','TimePresetList','TimeRuleList','StatsSnapshot','UpdateStatus','InjectStatus','CardGroupList','CardGroupGet','CardGroupExport','PluginList','PluginControlList')
if ($Operation -notin $safeUiOps -and [string]::IsNullOrWhiteSpace($ExpectedStateToken)) { throw "$Operation requires -ExpectedStateToken from a single fresh GetState snapshot (stale/missing token rejected)." }
$genericOps = @('Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetList','TimePresetCreate','TimePresetUpdate','TimePresetDelete','TimeRuleList','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete','StatsSnapshot','RestoreStats','UpdateStatus','DownloadUpdate','LaunchGame','LaunchPlatform','InjectGame','InjectStatus','CardGroupList','CardGroupGet','CardGroupCreate','CardGroupUpdate','CardGroupDelete','CardGroupCopy','CardGroupImport','CardGroupExport','PluginList','PluginSetEnabled','PluginControlList','PluginControlInvoke')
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
    if ($Operation -in @('CardGroupGet','CardGroupCreate','CardGroupUpdate','CardGroupDelete','CardGroupCopy','CardGroupImport','CardGroupExport') -and [string]::IsNullOrWhiteSpace($GroupName)) { throw "$Operation requires -GroupName." }
    if ($Operation -eq 'CardGroupCopy' -and [string]::IsNullOrWhiteSpace($NewGroupName)) { throw 'CardGroupCopy requires -NewGroupName.' }
    if ($Operation -in @('PluginSetEnabled','PluginControlList','PluginControlInvoke') -and [string]::IsNullOrWhiteSpace($PluginId)) { throw "$Operation requires -PluginId." }
    if ($Operation -eq 'PluginControlInvoke' -and $ControlIndex -lt 0) { throw 'PluginControlInvoke requires -ControlIndex.' }
    if ($Operation -eq 'RestoreStats' -and [string]::IsNullOrWhiteSpace($BackupJsonB64)) { throw 'RestoreStats requires -BackupJsonB64 (from StatsSnapshot/ResetStats payload).' }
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
    if ($Confirm) { $params.confirm = $true }
    if ($GroupName) { $params.groupName = $GroupName }
    if ($NewGroupName) { $params.newGroupName = $NewGroupName }
    if ($PluginId) { $params.pluginId = $PluginId }
    if ($ControlIndex -ge 0) { $params.controlIndex = $ControlIndex }
    if ($ControlValue) { $params.controlValue = [bool]::Parse($ControlValue) }
    if ($CardsJson) { $params.cards = $CardsJson | ConvertFrom-Json }
    if ($BackupJsonB64) { $params.backupJsonB64 = $BackupJsonB64 }
    if ($Overwrite) { $params.overwrite = [bool]::Parse($Overwrite) }
    if ($Operation -in $genericOps) {
        $paramsJson = $params | ConvertTo-Json -Compress
        $ParamsJsonB64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($paramsJson))
    }
}
$enabledField = if ($Operation -eq 'ResetStats') { if ($Confirm) { 'true' } else { 'false' } } elseif ($Enabled) { $Enabled } else { '' }; $minutesField = if ($Minutes -gt 0) { $Minutes } else { '' }; $slotField = if ($DeckSlot -gt 0) { $DeckSlot } else { '' }; $ruleField = if ($RuleIndex -ge 0) { $RuleIndex } else { '' }
$request = @("schema=2", "requestId=$requestId", "channel=$Channel", "version=$([string]$build.version)", "buildTimestampPacific=$([string]$build.buildTimestampPacific)", "artifactId=$([string]$build.artifactId)", "deploymentId=$DeploymentId", "appJarSha256=$jarHash", "processId=$ProcessId", "expiresAtEpochMs=$([DateTimeOffset]::UtcNow.AddSeconds([Math]::Min($TimeoutSeconds,30)).ToUnixTimeMilliseconds())", "operation=$op", "expectedStateToken=$ExpectedStateToken", "runMode=$RunMode", "strategyId=$StrategyId", "deckSlot=$slotField", "enabled=$enabledField", "minutes=$minutesField", "presetId=$PresetId", "ruleIndex=$ruleField", "startTime=$StartTime", "endTime=$EndTime", "expectedRuleToken=$ExpectedRuleToken", "paramsJsonB64=$ParamsJsonB64") -join "`n"
$lock = $null
try {
    $lock = [System.IO.File]::Open($lockPath,[System.IO.FileMode]::OpenOrCreate,[System.IO.FileAccess]::ReadWrite,[System.IO.FileShare]::None)
    if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'Control request slot became busy.' }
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
if ($null -eq $response) { throw "Control timed out; PID $ProcessId did not acknowledge request." }
if ([string]$response.processId -and [int64]$response.processId -ne $ProcessId) { throw 'Control response PID mismatch.' }
if ([string]$response.deploymentId -cne $DeploymentId -or [string]$response.appJarSha256 -cne $jarHash -or ([string]$response.channel -and [string]$response.channel -cne $Channel)) { throw 'Control response artifact/channel identity mismatch.' }
if ([string]$response.accepted -cne 'true') { throw "Control rejected ${Operation}: $([string]$response.reason)" }
$response | ConvertTo-Json -Compress | Write-Output
