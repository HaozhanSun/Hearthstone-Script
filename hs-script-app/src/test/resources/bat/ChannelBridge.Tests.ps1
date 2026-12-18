$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..\..')).Path
$bat = Join-Path $root 'hs-script-app\src\main\resources\bat'
$module = Get-Content -LiteralPath (Join-Path $bat 'channel-bridge.psm1') -Raw
$control = Get-Content -LiteralPath (Join-Path $bat 'beta-control.ps1') -Raw
$ui = Get-Content -LiteralPath (Join-Path $bat 'beta-ui-command.ps1') -Raw
$selector = Get-Content -LiteralPath (Join-Path $bat 'set-beta-selector.ps1') -Raw
$deploy = Get-Content -LiteralPath (Join-Path $root 'build-and-deploy.ps1') -Raw
foreach ($required in @('Hearthstone Script','Hearthstone Script Beta','Hearthstone Script Release Candidate','release-channel.json','deployment-manifest.json','Get-FileHash','build.info','hs-script.pid.json','pid-marker-mismatch','channel-root-mismatch','Get-HsRuntimeKey')) {
    if ($module -notmatch [regex]::Escape($required)) { throw "channel-bridge missing $required" }
}
foreach ($bridge in @($control, $ui, $selector)) {
    if ($bridge -notmatch 'channel-bridge\.psm1') { throw 'bridge does not import channel-bridge' }
    if ($bridge -notmatch 'Assert-HsChannelIdentity') { throw 'bridge does not assert channel identity' }
    if ($bridge -notmatch 'Assert-HsPidMarker') { throw 'bridge does not assert pid marker' }
    if ($bridge -match "releaseChannel -cne 'beta'") { throw 'bridge still hardcodes beta channel' }
}
if ($control -notmatch 'SetDebugRun is Beta-only') { throw 'SetDebugRun must stay Beta-only' }
if ($control -notmatch 'FULL rule from one GetState snapshot') { throw 'schedule-rule full-field validation missing' }
if ($control -notmatch 'ExpectedStateToken from a single fresh GetState') { throw 'state token requirement missing' }
foreach ($op in @('Resume','CheckUpdate','ResetStats','OpenVersion','ClearLog','OpenSettingsTab','GetConfig','SetConfig','Statistics','TimePresetCreate','TimeRuleDelete','ParamsJsonB64')) {
    if ($control -notmatch [regex]::Escape($op)) { throw "generic op missing $op" }
}
if ($selector -notmatch '\$AsJson') { throw 'selector -AsJson missing' }
if ($deploy -notmatch 'Bridges ship to EVERY channel') { throw 'deploy must copy bridges to all channels' }
if ($deploy -match "if \(\`$Channel -eq 'beta'\) \{\s+Copy-Item") { throw 'deploy still beta-gates bridges' }
# RuntimeKey known vector: beta root -> FD3DED65832A61AFA24A40FC
Import-Module (Join-Path $bat 'channel-bridge.psm1') -Force
$key = Get-HsRuntimeKey 'C:\Users\yzjsh\Documents\Codex\2026-08-15\for-all-these-delay-short-are-2\outputs\Hearthstone Script Beta'
if ($key -cne 'FD3DED65832A61AFA24A40FC') { throw "runtimeKey mismatch: $key" }
if ((Resolve-HsChannel 'rc') -cne 'release-candidate') { throw 'rc alias broken' }
Write-Output 'ChannelBridge.Tests: PASS (channel table, every-layer assertion, marker PID, Beta-only debug-run, schedule full-rule+token, generic ops, selector AsJson, deploy all channels)'
