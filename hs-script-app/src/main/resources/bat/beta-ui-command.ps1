[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('ShowLog', 'CaptureWindow')][string]$Operation,
    [Parameter(Mandatory)][ValidateRange(1, 2147483647)][int]$ProcessId,
    [Parameter(Mandatory)][string]$DeploymentId,
    [string]$OutputPath,
    [ValidateSet('stable','beta','release-candidate','rc')][string]$Channel = 'beta',
    [string]$RuntimeRoot = $PSScriptRoot,
    [ValidateRange(1, 60)][int]$TimeoutSeconds = 10
)
$ErrorActionPreference = 'Stop'
if ($Operation -eq 'CaptureWindow' -and [string]::IsNullOrWhiteSpace($OutputPath)) {
    throw 'CaptureWindow requires an explicit -OutputPath.'
}
Import-Module (Join-Path $PSScriptRoot 'channel-bridge.psm1') -Force
$identity = Assert-HsChannelIdentity -Channel $Channel -RuntimeRoot $RuntimeRoot -DeploymentId $DeploymentId
$root = $identity.RuntimeRoot; $manifest = $identity.Manifest; $buildInfo = $identity.BuildInfo; $jarPath = $identity.JarPath
$Channel = $identity.Channel
$null = Assert-HsPidMarker -Identity $identity -ProcessId $ProcessId
Import-Module (Join-Path $PSScriptRoot 'beta-ui-window-capture.psm1') -Force
Initialize-HsScriptBetaArchiveSupport
$process = Get-CimInstance Win32_Process -Filter "ProcessId = $ProcessId" -ErrorAction SilentlyContinue
if ($null -eq $process -or [string]$process.Name -cne 'javaw.exe') { throw "Requested PID is not a running javaw.exe: $ProcessId" }
$startTime = (Get-Process -Id $ProcessId -ErrorAction Stop).StartTime.ToUniversalTime().Ticks
$commandLineStatus = Get-HsScriptBetaCommandLineStatus -CommandLine ([string]$process.CommandLine) -JarPath $jarPath
if ($commandLineStatus -eq 'MISMATCH') { throw 'Requested PID is not running the manifest-selected JAR.' }
$commandLineAvailable = $commandLineStatus -eq 'MATCH'
$requestId = [guid]::NewGuid().ToString('N')
$requestPath = Join-Path $root 'beta-ui.request'
$responsePath = Join-Path $root 'beta-ui.response'
$lockPath = Join-Path $root 'beta-ui.lock'
if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'UI command slot is busy; a previous request may still be pending.' }
$lock = $null
try {
    $lock = [System.IO.File]::Open($lockPath, [System.IO.FileMode]::OpenOrCreate, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    if (Test-Path -LiteralPath $requestPath -PathType Leaf) { throw 'UI command slot became busy.' }
    Remove-Item -LiteralPath $responsePath -Force -ErrorAction SilentlyContinue
    $op = if ($Operation -eq 'ShowLog') { 'SHOW_LOG' } else { 'CAPTURE_WINDOW' }
    $request = @('schema=1', "requestId=$requestId", "operation=$op", "channel=$Channel", "processId=$ProcessId", "deploymentId=$DeploymentId", "expiresAtEpochMs=$([DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds).ToUnixTimeMilliseconds())") -join "`n"
    $temp = Join-Path $root ".beta-ui.request.$requestId.tmp"
    [System.IO.File]::WriteAllText($temp, $request + "`n", [System.Text.UTF8Encoding]::new($false))
    Move-Item -LiteralPath $temp -Destination $requestPath
} finally { if ($null -ne $lock) { $lock.Dispose() } }

$deadline = [DateTimeOffset]::UtcNow.AddSeconds($TimeoutSeconds)
$response = $null
while ([DateTimeOffset]::UtcNow -lt $deadline) {
    if (Test-Path -LiteralPath $responsePath -PathType Leaf) {
        $fields = @{}
        foreach ($line in (Get-Content -LiteralPath $responsePath)) { $i = $line.IndexOf('='); if ($i -gt 0) { $fields[$line.Substring(0, $i)] = $line.Substring($i + 1) } }
        if ([string]$fields.requestId -ceq $requestId) { $response = $fields; break }
    }
    Start-Sleep -Milliseconds 100
}
if ($null -eq $response) { throw "UI command timed out; PID $ProcessId did not acknowledge the request." }
Assert-HsScriptBetaAcknowledgement -Response $response -RequestId $requestId -ProcessId $ProcessId -DeploymentId $DeploymentId -Manifest $manifest -BuildInfo $buildInfo
$processAfter = Get-CimInstance Win32_Process -Filter "ProcessId = $ProcessId" -ErrorAction SilentlyContinue
if ($null -eq $processAfter -or [string]$processAfter.Name -cne 'javaw.exe' -or
    (Get-Process -Id $ProcessId -ErrorAction Stop).StartTime.ToUniversalTime().Ticks -ne $startTime) {
    throw 'PID exited or was reused during the command.'
}
if (-not $commandLineAvailable) { Write-Verbose 'Elevated process command line unavailable; exact in-app build identity and PID-bound acknowledgement verified.' }
if ($Operation -eq 'ShowLog') {
    Write-Output "Log panel shown channel=$Channel (PID=$ProcessId deployment=$DeploymentId)."
    return
}
if ([string]$response.windowTitle -cne $identity.WindowTitle) { throw "Acknowledged HWND is not the $($identity.WindowTitle) window." }
if ([string]$response.hwnd -notmatch '^\d+$') { throw 'App did not return a valid HWND.' }
$savedPath = Invoke-HsScriptBetaWindowCapture -WindowHandle ([long]$response.hwnd) -ProcessId $ProcessId -WindowTitle ([string]$response.windowTitle) -OutputPath $OutputPath
Write-Output "App window screenshot saved channel=$Channel : $savedPath (PID=$ProcessId deployment=$DeploymentId)."
