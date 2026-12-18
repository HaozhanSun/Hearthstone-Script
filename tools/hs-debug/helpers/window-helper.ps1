# HsDebugWindow scheduled-task helper (interactive session, RunLevel Highest).
# Elevated principal is required: the app runs elevated and UIPI blocks
# synthetic input / WM_CLOSE from a non-elevated helper.
# Register like capture-helper.ps1 with -TaskName HsDebugWindow.
# Request file lines: action, arg. Actions:
#   list | desktop <png path> | close <title substring> | close-nonmain
#   focus <title substring> | click <x,y> | key <SendKeys string>
# close-nonmain closes every javaw window except the main hs-script-beta one.
param(
  [string]$ArtifactsDir = $(if ($env:HS_DEBUG_ARTIFACTS_DIR) { $env:HS_DEBUG_ARTIFACTS_DIR } else { 'D:\HearthstoneScriptArtifacts' })
)
$ErrorActionPreference = 'Stop'
$reqFile = Join-Path $ArtifactsDir 'hs-debug-window-request.txt'
$resFile = Join-Path $ArtifactsDir 'hs-debug-window-result.txt'
Add-Type @"
using System; using System.Text; using System.Runtime.InteropServices;
public class WinEnum {
  public delegate bool EnumProc(IntPtr h, IntPtr l);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
  [DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
}
"@
function Get-JavaWindows {
  $script:list = @()
  $cb = [WinEnum+EnumProc]{ param($h,$l)
    if ([WinEnum]::IsWindowVisible($h)) {
      $sb = New-Object Text.StringBuilder 512
      [void][WinEnum]::GetWindowText($h,$sb,512)
      $title = $sb.ToString()
      if ($title) { $pid2=0; [void][WinEnum]::GetWindowThreadProcessId($h,[ref]$pid2)
        $script:list += [pscustomobject]@{Handle=$h;Pid=$pid2;Title=$title} }
    }; return $true }
  [void][WinEnum]::EnumWindows($cb,[IntPtr]::Zero); return $script:list
}
try {
  $lines = Get-Content $reqFile
  $action = $lines[0].Trim(); $arg = if ($lines.Count -gt 1) { $lines[1].Trim() } else { '' }
  $javaPids = (Get-Process javaw -ErrorAction SilentlyContinue).Id
  $wins = Get-JavaWindows | Where-Object { $javaPids -contains $_.Pid }
  if ($action -eq 'list') {
    ($wins | ForEach-Object { "$($_.Pid) $($_.Handle) $($_.Title)" }) -join "`n" | Set-Content $resFile
  } elseif ($action -eq 'desktop') {
    Add-Type -AssemblyName System.Windows.Forms,System.Drawing
    $b = [Windows.Forms.SystemInformation]::VirtualScreen
    $bmp = New-Object Drawing.Bitmap $b.Width,$b.Height
    $g = [Drawing.Graphics]::FromImage($bmp)
    $g.CopyFromScreen($b.X,$b.Y,0,0,$bmp.Size)
    $bmp.Save($arg,[Drawing.Imaging.ImageFormat]::Png); $g.Dispose(); $bmp.Dispose()
    "OK $arg" | Set-Content $resFile
  } elseif ($action -eq 'close-nonmain') {
    $targets = $wins | Where-Object { $_.Title -ne 'hs-script-beta' }
    foreach ($t in $targets) { [void][WinEnum]::PostMessage($t.Handle,0x0010,[IntPtr]::Zero,[IntPtr]::Zero) }
    "CLOSED $($targets.Count): $(($targets | ForEach-Object {$_.Title}) -join '; ')" | Set-Content $resFile
  } elseif ($action -eq 'close') {
    $target = $wins | Where-Object { $_.Title -like "*$arg*" -and $_.Title -ne 'hs-script-beta' } | Select-Object -First 1
    if (-not $target) { "NOTFOUND $arg" | Set-Content $resFile }
    else { [void][WinEnum]::PostMessage($target.Handle,0x0010,[IntPtr]::Zero,[IntPtr]::Zero)
           "CLOSED $($target.Title)" | Set-Content $resFile }
  } elseif ($action -eq 'click') {
    Add-Type -AssemblyName System.Windows.Forms
    $xy = $arg -split ','
    [Windows.Forms.Cursor]::Position = New-Object Drawing.Point([int]$xy[0],[int]$xy[1])
    Start-Sleep -Milliseconds 200
    Add-Type @"
using System; using System.Runtime.InteropServices;
public class MouseClick { [DllImport("user32.dll")] public static extern void mouse_event(uint f,uint x,uint y,uint d,IntPtr e); }
"@
    [MouseClick]::mouse_event(0x0002,0,0,0,[IntPtr]::Zero); Start-Sleep -Milliseconds 80
    [MouseClick]::mouse_event(0x0004,0,0,0,[IntPtr]::Zero)
    "CLICKED $arg" | Set-Content $resFile
  } elseif ($action -eq 'key') {
    Add-Type -AssemblyName System.Windows.Forms
    [Windows.Forms.SendKeys]::SendWait($arg)
    "KEY $arg" | Set-Content $resFile
  } elseif ($action -eq 'focus') {
    $target = $wins | Where-Object { $_.Title -like "*$arg*" } | Select-Object -First 1
    if ($target) { [void][WinEnum]::SetForegroundWindow($target.Handle); "FOCUSED $($target.Title)" | Set-Content $resFile }
    else { "NOTFOUND $arg" | Set-Content $resFile }
  } else { "ERROR unknown action $action" | Set-Content $resFile }
} catch { "ERROR $($_.Exception.Message)" | Set-Content $resFile }
