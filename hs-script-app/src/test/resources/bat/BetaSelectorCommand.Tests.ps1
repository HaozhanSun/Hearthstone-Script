$ErrorActionPreference = 'Stop'
$sourcePath = Join-Path $PSScriptRoot '..\..\..\main\resources\bat\set-beta-selector.ps1'
if (-not (Test-Path -LiteralPath $sourcePath -PathType Leaf)) { throw "Selector helper missing: $sourcePath" }
$source = Get-Content -LiteralPath $sourcePath -Raw
$watcherPath = Join-Path $PSScriptRoot '..\..\..\main\java\club\xiaojiawei\hsscript\status\BetaSelectorCommandWatcher.kt'
if (-not (Test-Path -LiteralPath $watcherPath -PathType Leaf)) { throw "Selector watcher missing: $watcherPath" }
$watcherSource = Get-Content -LiteralPath $watcherPath -Raw
$managerPath = Join-Path $PSScriptRoot '..\..\..\main\java\club\xiaojiawei\hsscript\status\DeckStrategyManager.kt'
if (-not (Test-Path -LiteralPath $managerPath -PathType Leaf)) { throw "Selector manager missing: $managerPath" }
$managerSource = Get-Content -LiteralPath $managerPath -Raw
$controllerPath = Join-Path $PSScriptRoot '..\..\..\main\java\club\xiaojiawei\hsscript\controller\javafx\MainController.kt'
if (-not (Test-Path -LiteralPath $controllerPath -PathType Leaf)) { throw "Main controller missing: $controllerPath" }
$controllerSource = Get-Content -LiteralPath $controllerPath -Raw
foreach ($required in @(
    "ValidateSet('CASUAL')",
    'ElementalMageMcts',
    'PirateWarriorMcts',
    'PirateDemonHunterMcts',
    'deployment-manifest.json',
    'build.info',
    'beta-selector.request',
    'beta-selector.response',
    'beta-selector.lock',
    'FileMode]::OpenOrCreate',
    'expiresAtEpochMs',
    'ManualTestLease',
    'CancelManualTestLease',
    'ResumeManualTestLease',
    'Pause',
    'CANCEL_MANUAL_TEST_LEASE',
    'RESUME_MANUAL_TEST',
    'PAUSE_MANUAL_TEST',
    'manualTestLeaseExpiresAtEpochMs',
    'manualTestLeaseState',
    'Move-Item -LiteralPath $temporaryPath -Destination $requestPath -Force'
)) {
    if ($source -notlike "*$required*") { throw "Beta selector helper is missing contract text: $required" }
}
if ($source -match '(?i)Start-Process|launch-as-admin|ConfigUtil|\.ini|startButton') {
    throw 'Beta selector helper must not launch, click, or write arbitrary config'
}
if ($source -notmatch 'fields\.accepted') { throw 'Beta selector helper must validate acknowledgement' }
foreach ($required in @(
    'request slot is occupied',
    'fields.buildTimestampPacific',
    'fields.artifactId',
    "fields.state -cne 'USER_DEFAULT'"
)) {
    if ($source -notlike "*$required*") { throw "Beta selector helper is missing acknowledgement/lock contract text: $required" }
}
foreach ($required in @(
    'beginBetaManualTestSelection',
    'cancelBetaManualTestSelection',
    'expireBetaManualTestSelectionIfDue',
    'BetaSelectorManualTestLeaseExpiryCoordinator',
    'Platform.runLater',
    'requestStartFromBetaManualTest',
    'requestPauseFromBetaManualTest',
    'reserveBetaManualTestStart',
    'releaseReservedBetaManualTestStart'
)) {
    if ($watcherSource -notlike "*$required*") { throw "Beta selector watcher is missing manual-test lease contract text: $required" }
}
foreach ($required in @(
    'requestStartFromBetaManualTest',
    'requestPauseFromBetaManualTest',
    'ManualStartRecoveryPolicy.evaluate',
    'PauseStatus.setPauseReturn(false)',
    'Core.start(force = true)',
    'PauseStatus.setPauseReturn(true)'
)) {
    if ($controllerSource -notlike "*$required*") { throw "Main controller is missing normal Start/Pause consumer contract: $required" }
}
if ($managerSource -notlike '*BETA_SELECTOR_MANUAL_TEST_LEASE_RESTORED*') {
    throw 'Beta selector manager is missing manual-test lease restore logging'
}
if ($managerSource -notlike '*Platform.isFxApplicationThread()*') {
    throw 'Beta selector lease restoration must enforce the JavaFX application thread'
}
$prepareMode = $watcherSource.IndexOf('BetaSelectorRuntimeSelectionApplyPolicy.prioritizeMode', [System.StringComparison]::Ordinal)
$publishStrategy = $watcherSource.IndexOf('DeckStrategyManager.currentDeckStrategy = strategy', [System.StringComparison]::Ordinal)
if ($prepareMode -lt 0 -or $publishStrategy -lt 0 -or $prepareMode -gt $publishStrategy) {
    throw 'Beta selector must prioritize requested mode before publishing the strategy to the controller listener'
}
Write-Output 'BetaSelectorCommand.Tests: PASS (allowlist, manifest identity, atomic request, acknowledgement, no launch/config mutation)'
