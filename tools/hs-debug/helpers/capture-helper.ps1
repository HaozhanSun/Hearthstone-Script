# HsDebugCapture scheduled-task helper (interactive session, RunLevel Highest).
# SSH runs in session 0; the app window lives in session 1, so capture must
# run from an interactive scheduled task. Register once, e.g.:
#   $a = New-ScheduledTaskAction -Execute <pwsh> -Argument '-NoProfile -WindowStyle Hidden -File <this file>'
#   $p = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Highest
#   Register-ScheduledTask -TaskName HsDebugCapture -Action $a -Principal $p -Force
# Removal: Unregister-ScheduledTask HsDebugCapture
param(
  [string]$BetaRoot = $env:HS_DEBUG_BETA_ROOT,
  [string]$ArtifactsDir = $(if ($env:HS_DEBUG_ARTIFACTS_DIR) { $env:HS_DEBUG_ARTIFACTS_DIR } else { 'D:\HearthstoneScriptArtifacts' })
)
$ErrorActionPreference = 'Stop'
$req = Join-Path $ArtifactsDir 'hs-debug-capture-request.txt'
$res = Join-Path $ArtifactsDir 'hs-debug-capture-result.txt'
try {
  if (-not $BetaRoot) { throw 'HS_DEBUG_BETA_ROOT not set' }
  $out = (Get-Content $req -Raw).Trim()
  $m = Get-Content "$BetaRoot\deployment-manifest.json" -Raw | ConvertFrom-Json
  $p = Get-Process javaw | Select-Object -First 1
  & "$BetaRoot\beta-ui-command.ps1" -Operation CaptureWindow -ProcessId $p.Id -DeploymentId $m.deploymentId -RuntimeRoot $BetaRoot -OutputPath $out
  "OK $out" | Set-Content $res
} catch {
  "ERROR $($_.Exception.Message)" | Set-Content $res
}
