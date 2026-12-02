Set-StrictMode -Version Latest

function Assert-HsScriptBetaBuildIdentity {
    param(
        [Parameter(Mandatory)][object]$Manifest,
        [Parameter(Mandatory)][System.Collections.IDictionary]$BuildInfo
    )
    foreach ($field in @('releaseChannel', 'runtimeDirectoryName', 'deploymentId', 'buildTimestampPacific', 'appJar', 'appJarSha256')) {
        if ([string]::IsNullOrWhiteSpace([string]$Manifest.$field)) { throw "Beta manifest is missing required identity field: $field" }
    }
    foreach ($field in @('channel', 'version', 'artifactId', 'buildTimestampPacific')) {
        if (-not $BuildInfo.Contains($field) -or [string]::IsNullOrWhiteSpace([string]$BuildInfo[$field])) {
            throw "Embedded Beta build.info is missing required identity field: $field"
        }
    }
    if ([string]$Manifest.releaseChannel -cne 'beta' -or
        [string]$Manifest.runtimeDirectoryName -cne 'Hearthstone Script Beta' -or
        [string]$BuildInfo['channel'] -cne [string]$Manifest.releaseChannel -or
        [string]$BuildInfo['buildTimestampPacific'] -cne [string]$Manifest.buildTimestampPacific) {
        throw 'Manifest and embedded Beta build identity do not match.'
    }
}

function Get-HsScriptBetaCommandLineStatus {
    param([AllowNull()][string]$CommandLine, [Parameter(Mandatory)][string]$JarPath)
    if ([string]::IsNullOrWhiteSpace($CommandLine)) { return 'UNAVAILABLE' }
    $pattern = '(?i)(?:^|\s)-jar\s+"?' + [regex]::Escape($JarPath) + '"?(?:\s|$)'
    if ($CommandLine -match $pattern) { return 'MATCH' }
    return 'MISMATCH'
}

function Assert-HsScriptBetaAcknowledgement {
    param(
        [Parameter(Mandatory)][System.Collections.IDictionary]$Response,
        [Parameter(Mandatory)][string]$RequestId,
        [Parameter(Mandatory)][int]$ProcessId,
        [Parameter(Mandatory)][string]$DeploymentId,
        [Parameter(Mandatory)][object]$Manifest,
        [Parameter(Mandatory)][System.Collections.IDictionary]$BuildInfo
    )
    if ([string]$Response.requestId -cne $RequestId) { throw 'Beta UI acknowledgement request ID mismatch.' }
    if ([string]$Response.accepted -ine 'true') { throw "Beta app rejected the UI command: $([string]$Response.reason)" }
    if ([int]$Response.processId -ne $ProcessId -or [string]$Response.deploymentId -cne $DeploymentId) {
        throw 'Beta UI acknowledgement PID/deployment identity mismatch.'
    }
    if ([string]$Response.buildVersion -cne [string]$BuildInfo['version'] -or
        [string]$Response.artifactId -cne [string]$BuildInfo['artifactId'] -or
        [string]$Response.buildTimestampPacific -cne [string]$Manifest.buildTimestampPacific -or
        [string]$Response.appJarSha256 -cne [string]$Manifest.appJarSha256) {
        throw 'Beta UI acknowledgement does not prove the manifest-selected embedded build.'
    }
}

function Capture-HsScriptBetaWindowNative {
    param(
        [Parameter(Mandatory)][long]$WindowHandle,
        [Parameter(Mandatory)][int]$ProcessId,
        [Parameter(Mandatory)][string]$WindowTitle,
        [Parameter(Mandatory)][string]$OutputPath
    )
    if ($WindowTitle -cne 'hs-script-beta') { throw "Refusing non-Beta app window title: $WindowTitle" }
    if ($null -eq ('HsScriptBetaWindowCapture' -as [type])) {
        Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;
public static class HsScriptBetaWindowCapture {
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr hWnd, IntPtr hdc, uint flags);
    public static void Capture(long handle, int expectedPid, string expectedTitle, string outputPath) {
        IntPtr hwnd = new IntPtr(handle);
        if (!IsWindow(hwnd) || !IsWindowVisible(hwnd)) throw new InvalidOperationException("Target Beta window is unavailable or hidden.");
        uint ownerPid; GetWindowThreadProcessId(hwnd, out ownerPid);
        if (ownerPid != expectedPid) throw new InvalidOperationException("HWND owner PID does not match the requested Beta PID.");
        StringBuilder title = new StringBuilder(512); GetWindowText(hwnd, title, title.Capacity);
        if (!String.Equals(title.ToString(), expectedTitle, StringComparison.Ordinal)) throw new InvalidOperationException("HWND title is not hs-script-beta.");
        RECT rect; if (!GetWindowRect(hwnd, out rect)) throw new InvalidOperationException("Cannot read Beta window bounds.");
        int width = rect.Right - rect.Left, height = rect.Bottom - rect.Top;
        if (width < 100 || height < 100 || width > 10000 || height > 10000) throw new InvalidOperationException("Beta window bounds are invalid.");
        using (Bitmap bitmap = new Bitmap(width, height)) using (Graphics graphics = Graphics.FromImage(bitmap)) {
            IntPtr hdc = graphics.GetHdc(); bool rendered;
            try { rendered = PrintWindow(hwnd, hdc, 2); } finally { graphics.ReleaseHdc(hdc); }
            if (!rendered) throw new InvalidOperationException("PrintWindow could not capture the Beta app window.");
            bitmap.Save(outputPath, ImageFormat.Png);
        }
    }
}
'@
    }
    $fullOutput = [System.IO.Path]::GetFullPath($OutputPath)
    $parent = Split-Path -Parent $fullOutput
    if (-not (Test-Path -LiteralPath $parent -PathType Container)) { throw "Screenshot output directory does not exist: $parent" }
    [HsScriptBetaWindowCapture]::Capture($WindowHandle, $ProcessId, $WindowTitle, $fullOutput)
    if (-not (Test-Path -LiteralPath $fullOutput -PathType Leaf) -or (Get-Item -LiteralPath $fullOutput).Length -le 0) {
        throw "Window capture did not write a screenshot: $fullOutput"
    }
    return $fullOutput
}

function Invoke-HsScriptBetaWindowCapture {
    param(
        [Parameter(Mandatory)][long]$WindowHandle,
        [Parameter(Mandatory)][int]$ProcessId,
        [Parameter(Mandatory)][string]$WindowTitle,
        [Parameter(Mandatory)][string]$OutputPath,
        [scriptblock]$CaptureProvider
    )
    if ($WindowHandle -le 0) { throw 'Beta app HWND is missing.' }
    if ($WindowTitle -cne 'hs-script-beta') { throw "Refusing unexpected window title: $WindowTitle" }
    if ($null -eq $CaptureProvider) {
        Capture-HsScriptBetaWindowNative -WindowHandle $WindowHandle -ProcessId $ProcessId -WindowTitle $WindowTitle -OutputPath $OutputPath
    } else {
        $null = & $CaptureProvider $WindowHandle $ProcessId $WindowTitle $OutputPath
    }
    $path = [System.IO.Path]::GetFullPath($OutputPath)
    if (-not (Test-Path -LiteralPath $path -PathType Leaf) -or (Get-Item -LiteralPath $path).Length -le 0) {
        throw "Screenshot provider did not write the requested file: $path"
    }
    return $path
}

Export-ModuleMember -Function Assert-HsScriptBetaBuildIdentity, Get-HsScriptBetaCommandLineStatus, Assert-HsScriptBetaAcknowledgement, Invoke-HsScriptBetaWindowCapture
