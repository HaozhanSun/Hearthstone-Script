$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..\..')).Path
$script = (Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\resources\bat\beta-control.ps1') -Raw) + (Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\resources\bat\channel-bridge.psm1') -Raw)
$protocol = Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaControlCommand.kt') -Raw
$watcher = Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaControlCommandWatcher.kt') -Raw
foreach ($operation in @('GetState','Start','Pause','Select','SaveDefaultDeck','SetAutoStart','SetDebugRun','SetScheduleRule','SetSchedulePriority','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetList','TimePresetCreate','TimePresetUpdate','TimePresetDelete','TimeRuleList','TimeRuleCreate','TimeRuleUpdate','TimeRuleDelete','StatsSnapshot','RestoreStats','UpdateStatus','DownloadUpdate','LaunchGame','LaunchPlatform','InjectGame','InjectStatus','CardGroupList','CardGroupGet','CardGroupCreate','CardGroupUpdate','CardGroupDelete','CardGroupCopy','CardGroupImport','CardGroupExport','PluginList','PluginSetEnabled','PluginControlList','PluginControlInvoke')) {
    if ($script -notmatch [regex]::Escape($operation)) { throw "Missing CLI operation $operation" }
}
foreach ($required in @('ValidateSet','deployment-manifest.json','Get-FileHash','build.info','ProcessId','requestId','beta-control.lock','File]::Move','expectedStateToken','expectedRuleToken')) {
    if ($script -notmatch [regex]::Escape($required)) { throw "Missing identity/atomic/CAS contract $required" }
}
foreach ($forbidden in @('Invoke-Expression','Start-Process','cmd.exe','powershell.exe','iex')) {
    if ($script -match [regex]::Escape($forbidden)) { throw "Arbitrary execution is forbidden: $forbidden" }
}
if ($script -match 'manifest\.version|manifest\.artifactId') { throw 'Control client must not require fields absent from the deployment manifest schema.' }
foreach ($required in @('request-replayed','request-expiry-too-long','process-id-mismatch','manifest-app-hash-mismatch','operation-outcome-unknown','terminal-cleanup-pending','active-matchmaking','gameAlive','currentSessionReady','processId')) {
    if ($script + $protocol + $watcher -notmatch [regex]::Escape($required)) { throw "Missing safe-failure reason $required" }
}
foreach ($required in @('Confirm','ExpectedStateToken','requires -Confirm (destructive/fenced operation)','SaveDefaultDeck requires -DeckSlot')) {
    if ($script -notmatch [regex]::Escape($required)) { throw "Missing CLI guard $required" }
}
foreach ($stateField in @('effectiveDeckSlot','globalDeckSlot','debugRunRefusalReason','updateChecking','updateCheckResult')) {
    if ($protocol + $watcher -notmatch [regex]::Escape($stateField)) { throw "Missing reported state field $stateField" }
}
foreach ($casField in @('scheduleDigest','scheduleSnapshot','WORK_TIME_RULE_HIGH_PRIORITY','debugSnapshot.state.name','debugSnapshot.endEpochMillis','effectiveDeckSlot','globalDeckSlot','deckSlot','configDigest','configSnapshot','timeSnapshot')) {
    if ($watcher -notmatch [regex]::Escape($casField)) { throw "State token omits mutable CAS field $casField" }
}

if ($script -notmatch 'schema=2') { throw 'Beta control client must speak schema 2.' }
foreach ($field in @('paramsJsonB64','ParamsJsonB64','genericOps')) {
    if ($script -notmatch [regex]::Escape($field)) { throw "Missing group-C params field $field" }
}
foreach ($field in @('"settingsTab=','"configKey=','"statsStart=')) {
    if ($script -match [regex]::Escape($field)) { throw "Schema-2 wire must not carry named field $field; use paramsJsonB64" }
}
foreach ($forbiddenKey in @('PLATFORM_PASSWORD','GAME_PATH','ALLOW_GAME_INJECT','POWER_BOOT','EXIT_HOT_KEY','SHUTDOWN')) {
    if ($script -match [regex]::Escape($forbiddenKey)) { throw "Bridge client must not expose $forbiddenKey" }
}
Write-Output 'BetaControlCommand.Tests: PASS (typed allowlist, manifest/hash/BuildInfo/PID identity, expiry/replay/CAS, idle/rank/session fences, schema-2 settings/statistics/time surface, no arbitrary execution)'
