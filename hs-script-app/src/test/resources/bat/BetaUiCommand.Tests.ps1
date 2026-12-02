$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..\..\..')).Path
$commandPath = Join-Path $root 'hs-script-app\src\main\resources\bat\beta-ui-command.ps1'
$modulePath = Join-Path $root 'hs-script-app\src\main\resources\bat\beta-ui-window-capture.psm1'
$watcherPath = Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaUiCommandWatcher.kt'
$protocolPath = Join-Path $root 'hs-script-app\src\main\java\club\xiaojiawei\hsscript\status\BetaUiCommand.kt'
$deployPath = Join-Path $root 'build-and-deploy.ps1'
foreach ($path in @($commandPath, $modulePath, $watcherPath, $protocolPath, $deployPath)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required Beta UI command source is missing: $path" }
}
$command = Get-Content -LiteralPath $commandPath -Raw
$module = Get-Content -LiteralPath $modulePath -Raw
$watcher = Get-Content -LiteralPath $watcherPath -Raw
$protocol = Get-Content -LiteralPath $protocolPath -Raw
$deploy = Get-Content -LiteralPath $deployPath -Raw
foreach ($required in @('ValidateSet(''ShowLog'', ''CaptureWindow'')', 'DeploymentId', 'ProcessId', 'beta-ui.request', 'beta-ui.response', 'deployment-manifest.json', 'appJarSha256', 'hs-script-beta', 'Invoke-HsScriptBetaWindowCapture', 'Get-HsScriptBetaCommandLineStatus', 'Assert-HsScriptBetaAcknowledgement', 'commandLineStatus -eq ''MISMATCH''', 'commandLineAvailable')) {
    if (-not $command.Contains($required)) { throw "Beta UI command lacks identity/operation contract: $required" }
}
if ($command -notmatch 'Assert-HsScriptBetaAcknowledgement[\s\S]*?Get-CimInstance Win32_Process') {
    throw 'Production consumer must require the fresh app-side identity proof before its post-command OS PID/start-time check.'
}
foreach ($required in @('GetWindowThreadProcessId', 'PrintWindow', 'IsWindowVisible', 'bitmap.Save(outputPath', 'ownerPid != expectedPid')) {
    if (-not $module.Contains($required)) { throw "Exact-window capture contract missing: $required" }
}
if ($command.Contains('$manifest.version')) { throw 'Beta UI command must not require a version field absent from the deployment manifest.' }
if (-not $command.Contains('Assert-HsScriptBetaBuildIdentity')) { throw 'Beta UI command must validate the embedded build identity using the shared policy.' }
Import-Module $modulePath -Force
$realShapeManifest = [pscustomobject][ordered]@{
    schema = 1; releaseChannel = 'beta'; runtimeDirectoryName = 'Hearthstone Script Beta'
    deploymentId = 'hs-script_v4.16.883-local-20261202-010229PST.jar|0123456789abcdef'
    buildTimestampPacific = '2026-12-02T01:02:29-08:00'
    appJar = 'hs-script_v4.16.883-local-20261202-010229PST.jar'; appJarSha256 = ('a' * 64)
}
$embeddedBuildInfo = [ordered]@{ version = 'v4.16.883-local-20261202-010229PST'; artifactId = 'hs-script-app'; channel = 'beta'; buildTimestampPacific = '2026-12-02T01:02:29-08:00' }
Assert-HsScriptBetaBuildIdentity -Manifest $realShapeManifest -BuildInfo $embeddedBuildInfo
$expectedJar = Join-Path $env:TEMP 'Hearthstone Script Beta\hs-script-beta.jar'
if ((Get-HsScriptBetaCommandLineStatus -CommandLine '' -JarPath $expectedJar) -cne 'UNAVAILABLE') {
    throw 'An elevated JVM with blank CIM CommandLine must continue to the app-side identity handshake.'
}
if ((Get-HsScriptBetaCommandLineStatus -CommandLine "javaw.exe -jar `"$expectedJar`"" -JarPath $expectedJar) -cne 'MATCH') {
    throw 'A visible command line for the manifest JAR should pass the OS preflight.'
}
if ((Get-HsScriptBetaCommandLineStatus -CommandLine 'javaw.exe -jar C:\stale\old.jar' -JarPath $expectedJar) -cne 'MISMATCH') {
    throw 'A visible command line for a different JAR must remain rejected.'
}
$ack = [ordered]@{
    requestId = 'fresh-request'; accepted = 'true'; processId = '9876'; deploymentId = $realShapeManifest.deploymentId
    buildVersion = $embeddedBuildInfo.version; artifactId = $embeddedBuildInfo.artifactId
    buildTimestampPacific = $realShapeManifest.buildTimestampPacific; appJarSha256 = $realShapeManifest.appJarSha256
}
Assert-HsScriptBetaAcknowledgement -Response $ack -RequestId 'fresh-request' -ProcessId 9876 -DeploymentId $realShapeManifest.deploymentId -Manifest $realShapeManifest -BuildInfo $embeddedBuildInfo
foreach ($mutation in @(
    @{ field = 'requestId'; value = 'stale-request' },
    @{ field = 'processId'; value = '9875' },
    @{ field = 'deploymentId'; value = 'wrong-deployment' },
    @{ field = 'buildVersion'; value = 'old-version' },
    @{ field = 'artifactId'; value = 'wrong-artifact' },
    @{ field = 'buildTimestampPacific'; value = 'old-build' },
    @{ field = 'appJarSha256'; value = ('b' * 64) }
)) {
    $badAck = @{}; foreach ($key in $ack.Keys) { $badAck[$key] = $ack[$key] }; $badAck[$mutation.field] = $mutation.value
    $rejectedAck = $false
    try { Assert-HsScriptBetaAcknowledgement -Response $badAck -RequestId 'fresh-request' -ProcessId 9876 -DeploymentId $realShapeManifest.deploymentId -Manifest $realShapeManifest -BuildInfo $embeddedBuildInfo } catch { $rejectedAck = $true }
    if (-not $rejectedAck) { throw "Unsafe acknowledgement mutation was accepted: $($mutation.field)" }
}
$negativeAck = @{}; foreach ($key in $ack.Keys) { $negativeAck[$key] = $ack[$key] }; $negativeAck.accepted = 'false'; $negativeAck.reason = 'runtime-identity-unavailable'
$negativeAckRejected = $false
try { Assert-HsScriptBetaAcknowledgement -Response $negativeAck -RequestId 'fresh-request' -ProcessId 9876 -DeploymentId $realShapeManifest.deploymentId -Manifest $realShapeManifest -BuildInfo $embeddedBuildInfo } catch { $negativeAckRejected = $true }
if (-not $negativeAckRejected) { throw 'An app-side rejection must not be accepted as identity proof.' }
$mismatchRejected = $false
$mismatchedBuildInfo = [ordered]@{ version = $embeddedBuildInfo.version; artifactId = $embeddedBuildInfo.artifactId; channel = $embeddedBuildInfo.channel }
$mismatchedBuildInfo['buildTimestampPacific'] = 'wrong'
try { Assert-HsScriptBetaBuildIdentity -Manifest $realShapeManifest -BuildInfo $mismatchedBuildInfo } catch { $mismatchRejected = $true }
if (-not $mismatchRejected) { throw 'Manifest/build.info timestamp mismatch must be rejected.' }
foreach ($required in @('BetaUiCommandPolicy.validate', 'ProcessHandle.current().pid()', 'runtimeIdentity()', 'showLogPanelFromCommand')) {
    if (-not $watcher.Contains($required)) { throw "App-side command identity/dispatch contract missing: $required" }
}
if (-not $protocol.Contains('CAPTURE_WINDOW') -or -not $protocol.Contains('SHOW_LOG')) { throw 'App protocol does not allowlist both UI operations.' }
if ($deploy -notmatch 'betaUiCommandSource' -or $deploy -notmatch 'betaUiCommandTest' -or $deploy -notmatch 'beta-ui-command\.ps1') {
    throw 'Checked-in Beta release path does not package and deploy the UI command.'
}

$tempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("beta-ui-capture-contract-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $tempDir | Out-Null
try {
    $target = Join-Path $tempDir 'hs-script-beta.png'
    $seen = [ordered]@{}
    $provider = {
        param($hwnd, $pidValue, $title, $path)
        $seen.hwnd = $hwnd; $seen.pid = $pidValue; $seen.title = $title; $seen.path = $path
        [System.IO.File]::WriteAllBytes($path, [byte[]](137, 80, 78, 71, 13, 10, 26, 10, 1))
    }.GetNewClosure()
    $saved = Invoke-HsScriptBetaWindowCapture -WindowHandle 12345 -ProcessId 9876 -WindowTitle 'hs-script-beta' -OutputPath $target -CaptureProvider $provider
    if ($saved -cne [System.IO.Path]::GetFullPath($target) -or -not (Test-Path -LiteralPath $target)) { throw 'Exact-window capture contract did not write the explicit path.' }
    $pngBytes = [System.IO.File]::ReadAllBytes($target)
    if ($pngBytes.Length -lt 8 -or [System.BitConverter]::ToString($pngBytes[0..7]) -cne '89-50-4E-47-0D-0A-1A-0A') { throw 'Screenshot output is not a PNG file.' }
    if ($seen.hwnd -ne 12345 -or $seen.pid -ne 9876 -or $seen.title -cne 'hs-script-beta' -or $seen.path -cne $target) { throw 'Capture provider did not receive the acknowledged HWND/PID/title/path.' }
    $rejected = $false
    try { Invoke-HsScriptBetaWindowCapture -WindowHandle 12345 -ProcessId 9876 -WindowTitle 'Hearthstone' -OutputPath $target -CaptureProvider $provider | Out-Null } catch { $rejected = $true }
    if (-not $rejected) { throw 'Capture accepted a non-app window title.' }
} finally {
    Remove-Module beta-ui-window-capture -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $tempDir -Recurse -Force
}
Write-Output 'BetaUiCommand.Tests: PASS (blank elevated CommandLine requires in-app identity proof; stale/wrong PID/deployment/JAR rejected; exact HWND owner/title and deployment packaging)'
