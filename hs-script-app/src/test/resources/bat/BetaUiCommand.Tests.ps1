[CmdletBinding()]
param([switch]$HostProbe)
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
$command = (Get-Content -LiteralPath $commandPath -Raw) + (Get-Content -LiteralPath (Join-Path $root 'hs-script-app\src\main\resources\bat\channel-bridge.psm1') -Raw)
$module = Get-Content -LiteralPath $modulePath -Raw
$watcher = Get-Content -LiteralPath $watcherPath -Raw
$protocol = Get-Content -LiteralPath $protocolPath -Raw
$deploy = Get-Content -LiteralPath $deployPath -Raw
foreach ($required in @('ValidateSet(''ShowLog'', ''CaptureWindow'')', 'DeploymentId', 'ProcessId', 'beta-ui.request', 'beta-ui.response', 'deployment-manifest.json', 'appJarSha256', 'hs-script-beta', 'Invoke-HsScriptBetaWindowCapture', 'Get-HsScriptBetaCommandLineStatus', 'Assert-HsScriptBetaAcknowledgement', 'commandLineStatus -eq ''MISMATCH''', 'commandLineAvailable', 'Initialize-HsScriptBetaArchiveSupport')) {
    if (-not $command.Contains($required)) { throw "Beta UI command lacks identity/operation contract: $required" }
}
if ($command -notmatch 'Assert-HsScriptBetaAcknowledgement[\s\S]*?Get-CimInstance Win32_Process') {
    throw 'Production consumer must require the fresh app-side identity proof before its post-command OS PID/start-time check.'
}
foreach ($required in @('GetWindowThreadProcessId', 'PrintWindow', 'IsWindowVisible', 'EnumWindows', 'BitBlt', 'WritePng', 'HasNonBlackPixels', 'stagingOutput', 'ownerPid != expectedPid', 'UnobscuredScreenFallback')) {
    if (-not $module.Contains($required)) { throw "Exact-window capture contract missing: $required" }
}
if ($command.Contains('$manifest.version')) { throw 'Beta UI command must not require a version field absent from the deployment manifest.' }
if (-not $command.Contains('Assert-HsChannelIdentity')) { throw 'UI command must validate channel identity using the shared channel-bridge policy.' }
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
$wrongChannelManifest = [pscustomobject]@{ releaseChannel = 'release-candidate'; runtimeDirectoryName = 'Hearthstone Script Beta'; deploymentId = 'd'; buildTimestampPacific = 't'; appJar = 'a.jar'; appJarSha256 = ('a' * 64) }
$wrongChannelRejected = $false
try { Assert-HsScriptBetaBuildIdentity -Manifest $wrongChannelManifest -BuildInfo $embeddedBuildInfo } catch { $wrongChannelRejected = $true }
if (-not $wrongChannelRejected) { throw 'Release-candidate artifacts must not pass the Beta UI release selector.' }
foreach ($required in @('BetaUiCommandPolicy.validate', 'ProcessHandle.current().pid()', 'runtimeIdentity()', 'showLogPanelFromCommand')) {
    if (-not $watcher.Contains($required)) { throw "App-side command identity/dispatch contract missing: $required" }
}
if (-not $protocol.Contains('CAPTURE_WINDOW') -or -not $protocol.Contains('SHOW_LOG')) { throw 'App protocol does not allowlist both UI operations.' }
if ($deploy -notmatch 'betaUiCommandSource' -or $deploy -notmatch 'betaUiCommandTest' -or $deploy -notmatch 'beta-ui-command\.ps1') {
    throw 'Checked-in Beta release path does not package and deploy the UI command.'
}
if (-not $deploy.Contains("if (`$Channel -eq 'beta')") -or -not $deploy.Contains('$betaSelectorCommandTest') -or -not $deploy.Contains('$betaUiCommandTest')) {
    throw 'Beta UI and Beta release-selector contract tests must remain wired into the Beta release lane.'
}

Initialize-HsScriptBetaArchiveSupport
$captureType = Get-HsScriptBetaWindowCaptureType
if ($null -eq $captureType -or $null -eq $captureType.GetMethod('Capture')) { throw 'Native capture implementation did not compile on this PowerShell/.NET host.' }
$archiveRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("beta-ui-zip-host-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $archiveRoot | Out-Null
try {
    $source = Join-Path $archiveRoot 'build.info'; [System.IO.File]::WriteAllText($source, 'channel=beta')
    $archivePath = Join-Path ([System.IO.Path]::GetTempPath()) ("beta-ui-zip-probe-" + [guid]::NewGuid().ToString('N') + '.jar')
    [System.IO.Compression.ZipFile]::CreateFromDirectory($archiveRoot, $archivePath)
    $archive = [System.IO.Compression.ZipFile]::OpenRead($archivePath)
    try { if ($null -eq $archive.GetEntry('build.info')) { throw 'ZipFile archive identity probe failed.' } } finally { $archive.Dispose() }
    $invalidWindowRejected = $false
    try { [HsScriptBetaWindowCapture]::Capture(0, 99999, 'hs-script-beta', (Join-Path $archiveRoot 'invalid.png'), $false) | Out-Null } catch { $invalidWindowRejected = $true }
    if (-not $invalidWindowRejected -or (Test-Path (Join-Path $archiveRoot 'invalid.png'))) { throw 'Native capture must reject an invalid HWND before writing an image.' }
    $allBlackPixels = [byte[]]::new(4 * 8 * 8)
    if ([HsScriptBetaWindowCapture]::HasNonBlackPixels($allBlackPixels)) { throw 'An all-black frame must be rejected even when PrintWindow reports success.' }
    $visiblePixels = [byte[]]::new(4 * 8 * 8); $visiblePixels[1] = 1
    if (-not [HsScriptBetaWindowCapture]::HasNonBlackPixels($visiblePixels)) { throw 'A captured frame with visible RGB content must pass pixel validation.' }
} finally {
    Remove-Item -LiteralPath $archiveRoot -Recurse -Force
    if (Test-Path -LiteralPath $archivePath) { Remove-Item -LiteralPath $archivePath -Force }
}
if (-not $HostProbe) {
    $windowsPowerShell = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    if (Test-Path -LiteralPath $windowsPowerShell -PathType Leaf) {
        $hostOutput = & $windowsPowerShell -NoProfile -NonInteractive -ExecutionPolicy Bypass -File $PSCommandPath -HostProbe 2>&1
        if ($LASTEXITCODE -ne 0) { throw "Windows PowerShell 5.1 host probe failed: $($hostOutput -join [Environment]::NewLine)" }
        Write-Output ($hostOutput | Select-Object -Last 1)
    }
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
    $strategy = [System.Collections.Generic.List[string]]::new()
    $fallbackTarget = Join-Path $tempDir 'fallback.png'
    $primaryFailure = { $strategy.Add('PrintWindow') | Out-Null; $false }.GetNewClosure()
    $screenSuccess = {
        $strategy.Add('UnobscuredScreenFallback') | Out-Null
        [System.IO.File]::WriteAllBytes($fallbackTarget, [byte[]](137, 80, 78, 71, 13, 10, 26, 10, 2))
        return $true
    }.GetNewClosure()
    $selectedStrategy = Invoke-HsScriptBetaCaptureWithFallback -PrintWindowCapture $primaryFailure -ScreenFallbackCapture $screenSuccess
    if ($selectedStrategy -cne 'UnobscuredScreenFallback' -or ($strategy -join ',') -cne 'PrintWindow,UnobscuredScreenFallback' -or -not (Test-Path $fallbackTarget)) {
        throw 'A PrintWindow failure must reach the unobscured-screen fallback in order and write the explicit PNG path.'
    }
    $primarySuccess = { $strategy.Add('PrintWindowSuccess') | Out-Null; return $true }.GetNewClosure()
    $fallbackMustNotRun = { throw 'fallback must not run after primary success' }
    if ((Invoke-HsScriptBetaCaptureWithFallback -PrintWindowCapture $primarySuccess -ScreenFallbackCapture $fallbackMustNotRun) -cne 'PrintWindow') {
        throw 'A successful PrintWindow capture must not invoke the fallback.'
    }
    $blackFrameStrategy = [System.Collections.Generic.List[string]]::new()
    $blackFrameFallbackTarget = Join-Path $tempDir 'black-printwindow-fallback.png'
    $printWindowTrueWithBlackFrame = {
        $blackFrameStrategy.Add('PrintWindowReturnedTrue') | Out-Null
        $printWindowReturnedTrue = $true
        return ($printWindowReturnedTrue -and [HsScriptBetaWindowCapture]::HasNonBlackPixels($allBlackPixels))
    }.GetNewClosure()
    $blackFrameScreenFallback = {
        $blackFrameStrategy.Add('UnobscuredScreenFallback') | Out-Null
        [System.IO.File]::WriteAllBytes($blackFrameFallbackTarget, [byte[]](137, 80, 78, 71, 13, 10, 26, 10, 3))
        return $true
    }.GetNewClosure()
    $blackFrameSelected = Invoke-HsScriptBetaCaptureWithFallback -PrintWindowCapture $printWindowTrueWithBlackFrame -ScreenFallbackCapture $blackFrameScreenFallback
    if ($blackFrameSelected -cne 'UnobscuredScreenFallback' -or ($blackFrameStrategy -join ',') -cne 'PrintWindowReturnedTrue,UnobscuredScreenFallback' -or -not (Test-Path -LiteralPath $blackFrameFallbackTarget)) {
        throw 'A true PrintWindow result with an all-black frame must be rejected and use only the unobscured-screen fallback.'
    }
    $unsafeFallbackRejected = $false
    try { Invoke-HsScriptBetaCaptureWithFallback -PrintWindowCapture { $false } -ScreenFallbackCapture { $false } | Out-Null } catch { $unsafeFallbackRejected = $true }
    if (-not $unsafeFallbackRejected) { throw 'Capture must fail closed when neither PrintWindow nor safe unobscured-screen capture succeeds.' }
    $rejected = $false
    try { Invoke-HsScriptBetaWindowCapture -WindowHandle 12345 -ProcessId 9876 -WindowTitle 'Hearthstone' -OutputPath $target -CaptureProvider $provider | Out-Null } catch { $rejected = $true }
    if (-not $rejected) { throw 'Capture accepted a non-app window title.' }
} finally {
    Remove-Module beta-ui-window-capture -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $tempDir -Recurse -Force
}
Write-Output "BetaUiCommand.Tests: PASS (PowerShell $($PSVersionTable.PSVersion); manifest Beta selector; ZipFile host loading; native capture compiles; exact HWND/PID/title; black-frame validation; PrintWindow fallback and Beta release packaging)"
