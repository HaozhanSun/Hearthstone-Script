$ErrorActionPreference = 'Stop'
$sourcePath = Join-Path $PSScriptRoot '..\..\..\main\resources\bat\set-beta-selector.ps1'
if (-not (Test-Path -LiteralPath $sourcePath -PathType Leaf)) { throw "Selector helper missing: $sourcePath" }
$source = (Get-Content -LiteralPath $sourcePath -Raw) + (Get-Content -LiteralPath (Join-Path $PSScriptRoot '..\..\..\main\resources\bat\channel-bridge.psm1') -Raw)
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
    "ValidateSet('CASUAL', 'WILD')",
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
    'SetActiveScheduleRuleCasual',
    'schema=2',
    'SET_ACTIVE_SCHEDULE_RULE_CASUAL',
    'SchedulePresetId',
    'ScheduleRuleIndex',
    'ExpectedStartTime',
    'ExpectedEndTime',
    'expectedScheduleRunMode',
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
    'schedulePresetId',
    'scheduleRuleIndex',
    'scheduleRuleRunMode',
    'scheduleRuleStartTime',
    'scheduleRuleEndTime',
    'scheduleRuleStrategyId',
    'scheduleMismatch',
    'Schedule rule identity fields require SetActiveScheduleRuleCasual'
)) {
    if ($source -notlike "*$required*") { throw "Beta selector schedule update is missing contract text: $required" }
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

# Exercise the helper against an isolated synthetic Beta runtime and verify
# that WILD is only a selector request bound to the manifest/JAR identity.
$fixtureRoot = Join-Path (Join-Path ([System.IO.Path]::GetTempPath()) ("hs-beta-wild-selector-" + [guid]::NewGuid().ToString('N'))) 'Hearthstone Script Beta'
New-Item -ItemType Directory -Path $fixtureRoot -Force | Out-Null
$job = $null
try {
    $fixtureJar = Join-Path $fixtureRoot 'fixture.jar'
    Add-Type -AssemblyName System.IO.Compression
    $archive = [System.IO.Compression.ZipFile]::Open($fixtureJar, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        $entry = $archive.CreateEntry('build.info')
        $writer = [System.IO.StreamWriter]::new($entry.Open())
        try { $writer.Write("version=4.16.test`nbuildTimestampPacific=2026-12-02 12:00:00 PST`nartifactId=hs-script-app`nchannel=beta`n") }
        finally { $writer.Dispose() }
    } finally { $archive.Dispose() }
    @{ channel = 'beta'; runtimeDirectoryName = 'Hearthstone Script Beta' } | ConvertTo-Json |
        Set-Content -LiteralPath (Join-Path $fixtureRoot 'release-channel.json') -Encoding UTF8
    @{
        releaseChannel = 'beta'
        runtimeDirectoryName = 'Hearthstone Script Beta'
        deploymentId = 'fixture.jar|fixture-sha'
        appJar = 'fixture.jar'
        appJarSha256 = (Get-FileHash -LiteralPath $fixtureJar -Algorithm SHA256).Hash.ToLowerInvariant()
        buildTimestampPacific = '2026-12-02 12:00:00 PST'
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $fixtureRoot 'deployment-manifest.json') -Encoding UTF8
    # Marker must name a live Java process (control-standard identity).
    $sleepJava = Join-Path $fixtureRoot 'Sleep.java'
    'public class Sleep { public static void main(String[] a) throws Exception { Thread.sleep(60000); } }' |
        Set-Content -LiteralPath $sleepJava -Encoding UTF8
    $javaProc = Start-Process -FilePath 'java' -ArgumentList @('"' + $sleepJava + '"') -PassThru -WindowStyle Hidden
    Start-Sleep -Milliseconds 1500
    if ($javaProc.HasExited) { throw 'fixture java exited early' }
    @{
        processId = $javaProc.Id
        processStartTimeUtc = (Get-Process -Id $javaProc.Id).StartTime.ToUniversalTime().ToString('o')
        executablePath = (Get-Process -Id $javaProc.Id).Path
        releaseChannel = 'beta'
        runtimeDirectoryName = 'Hearthstone Script Beta'
        runtimeRoot = $fixtureRoot
        deploymentId = 'fixture.jar|fixture-sha'
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $fixtureRoot 'hs-script.pid.json') -Encoding UTF8

    $job = Start-Job -ScriptBlock {
        param($helper, $root)
        & $helper -Mode WILD -Strategy ElementalMageMcts -RuntimeRoot $root -ManualTestLease -TimeoutSeconds 20
    } -ArgumentList $sourcePath, $fixtureRoot
    $requestPath = Join-Path $fixtureRoot 'beta-selector.request'
    $deadline = [DateTimeOffset]::UtcNow.AddSeconds(20)
    while (-not (Test-Path -LiteralPath $requestPath -PathType Leaf) -and [DateTimeOffset]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 25
    }
    if (-not (Test-Path -LiteralPath $requestPath -PathType Leaf)) { $jobOut = Receive-Job -Job $job -ErrorAction SilentlyContinue 2>&1 | Out-String; throw "WILD selector helper did not publish its IPC request: $jobOut" }
    $requestFields = @{}
    foreach ($line in (Get-Content -LiteralPath $requestPath)) {
        $separator = $line.IndexOf('=')
        if ($separator -gt 0) { $requestFields[$line.Substring(0, $separator)] = $line.Substring($separator + 1) }
    }
    if ($requestFields.runMode -cne 'WILD' -or $requestFields.operation -cne 'SELECT' -or
        $requestFields.strategyId -cne 'e71234fa-12-elemental-mage-mcts-v1-2-9b1f-4d29-8f4f' -or
        $requestFields.channel -cne 'beta' -or $requestFields.deploymentId -cne 'fixture.jar|fixture-sha' -or
        [string]::IsNullOrWhiteSpace($requestFields.manualTestLeaseExpiresAtEpochMs)) {
        throw 'WILD request did not retain exact Beta identity, allowlisted strategy, and bounded manual lease'
    }
    @(
        'schema=1', "requestId=$($requestFields.requestId)", 'accepted=true', 'reason=accepted',
        'channel=beta', 'version=4.16.test', 'buildTimestampPacific=2026-12-02 12:00:00 PST',
        'artifactId=hs-script-app', 'deploymentId=fixture.jar|fixture-sha', 'runMode=WILD',
        "strategyId=$($requestFields.strategyId)", 'strategyName=Elemental Mage MCTS',
        'state=USER_DEFAULT', 'manualTestLeaseState=ACTIVE',
        "manualTestLeaseExpiresAtEpochMs=$($requestFields.manualTestLeaseExpiresAtEpochMs)", 'paused=true'
    ) -join "`n" | Set-Content -LiteralPath (Join-Path $fixtureRoot 'beta-selector.response') -Encoding UTF8
    $completed = Wait-Job -Job $job -Timeout 20
    if ($null -eq $completed -or $job.State -ne 'Completed') {
        Receive-Job -Job $job -ErrorAction SilentlyContinue | Out-Null
        throw 'WILD selector helper failed to accept the exact-identity acknowledgement'
    }
    Receive-Job -Job $job -ErrorAction Stop | Out-Null
    Write-Output 'BetaSelectorCommand.Tests: PASS (WILD IPC identity, strategy, bounded lease, selector-only operation)'
} finally {
    if ($null -ne $job) { Remove-Job -Job $job -Force -ErrorAction SilentlyContinue }
    if ($javaProc -and -not $javaProc.HasExited) { Stop-Process -Id $javaProc.Id -Force -ErrorAction SilentlyContinue }
    $fixtureParent = Split-Path -Parent $fixtureRoot
    if (Test-Path -LiteralPath $fixtureParent) { Remove-Item -LiteralPath $fixtureParent -Recurse -Force }
}
