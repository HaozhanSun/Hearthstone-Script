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
foreach ($required in @('ValidateSet(''ShowLog'', ''CaptureWindow'')', 'DeploymentId', 'ProcessId', 'beta-ui.request', 'beta-ui.response', 'deployment-manifest.json', 'appJarSha256', 'hs-script-beta', 'Invoke-HsScriptBetaWindowCapture')) {
    if (-not $command.Contains($required)) { throw "Beta UI command lacks identity/operation contract: $required" }
}
foreach ($required in @('GetWindowThreadProcessId', 'PrintWindow', 'IsWindowVisible', 'bitmap.Save(outputPath', 'ownerPid != expectedPid')) {
    if (-not $module.Contains($required)) { throw "Exact-window capture contract missing: $required" }
}
foreach ($required in @('BetaUiCommandPolicy.validate', 'ProcessHandle.current().pid()', 'runtimeIdentity()', 'showLogPanelFromCommand')) {
    if (-not $watcher.Contains($required)) { throw "App-side command identity/dispatch contract missing: $required" }
}
if (-not $protocol.Contains('CAPTURE_WINDOW') -or -not $protocol.Contains('SHOW_LOG')) { throw 'App protocol does not allowlist both UI operations.' }
if ($deploy -notmatch 'betaUiCommandSource' -or $deploy -notmatch 'betaUiCommandTest' -or $deploy -notmatch 'beta-ui-command\.ps1') {
    throw 'Checked-in Beta release path does not package and deploy the UI command.'
}

Import-Module $modulePath -Force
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
Write-Output 'BetaUiCommand.Tests: PASS (Beta PID/deployment binding, two operations, exact HWND owner/title, explicit screenshot write, deploy packaging)'
