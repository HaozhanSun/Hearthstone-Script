$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..\..')).Path
$script = Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\resources\bat\beta-control.ps1') -Raw
$protocol = Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaControlCommand.kt') -Raw
$watcher = Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaControlCommandWatcher.kt') -Raw
foreach ($operation in @('GetState','Start','Pause','Select','SaveDefaultDeck','SetAutoStart','SetDebugRun','SetScheduleRule','SetSchedulePriority','ShowLog','HideLog','OpenSettings','OpenStatistics','OpenTimeSettings','Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog')) {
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
foreach ($required in @('Confirm','ExpectedStateToken','ResetStats requires -Confirm','SaveDefaultDeck requires -DeckSlot')) {
    if ($script -notmatch [regex]::Escape($required)) { throw "Missing CLI guard $required" }
}
foreach ($stateField in @('effectiveDeckSlot','globalDeckSlot','debugRunRefusalReason','updateChecking','updateCheckResult')) {
    if ($protocol + $watcher -notmatch [regex]::Escape($stateField)) { throw "Missing reported state field $stateField" }
}
foreach ($casField in @('scheduleDigest','scheduleSnapshot','WORK_TIME_RULE_HIGH_PRIORITY','debugSnapshot.state.name','debugSnapshot.endEpochMillis','effectiveDeckSlot','globalDeckSlot','deckSlot')) {
    if ($watcher -notmatch [regex]::Escape($casField)) { throw "State token omits mutable CAS field $casField" }
}
Write-Output 'BetaControlCommand.Tests: PASS (typed allowlist, manifest/hash/BuildInfo/PID identity, expiry/replay/CAS, idle/rank/session fences, no arbitrary execution)'
