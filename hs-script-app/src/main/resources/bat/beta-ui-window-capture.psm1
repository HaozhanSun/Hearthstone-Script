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

function Initialize-HsScriptBetaArchiveSupport {
    if ($null -eq ('System.IO.Compression.ZipFile' -as [type])) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction Stop
    }
    if ($null -eq ('System.IO.Compression.ZipFile' -as [type])) {
        throw 'System.IO.Compression.FileSystem could not be loaded for the Beta manifest JAR.'
    }
}

function Get-HsScriptBetaWindowCaptureType {
    if ($null -eq ('HsScriptBetaWindowCapture' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.IO.Compression;
using System.Runtime.InteropServices;
using System.Text;
public static class HsScriptBetaWindowCapture {
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)] struct BITMAPINFOHEADER {
        public uint Size; public int Width, Height; public ushort Planes, BitCount; public uint Compression, ImageSize;
        public int XPelsPerMeter, YPelsPerMeter; public uint ColorsUsed, ColorsImportant;
    }
    [StructLayout(LayoutKind.Sequential)] struct BITMAPINFO { public BITMAPINFOHEADER Header; public uint Color; }
    delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr state);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr hwnd, uint attribute, out RECT value, int size);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr hWnd, IntPtr hdc, uint flags);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumWindowsProc callback, IntPtr state);
    [DllImport("gdi32.dll")] static extern IntPtr CreateCompatibleDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern bool DeleteDC(IntPtr hdc);
    [DllImport("gdi32.dll")] static extern IntPtr CreateDIBSection(IntPtr hdc, ref BITMAPINFO info, uint usage, out IntPtr bits, IntPtr section, uint offset);
    [DllImport("gdi32.dll")] static extern IntPtr SelectObject(IntPtr hdc, IntPtr obj);
    [DllImport("gdi32.dll")] static extern bool DeleteObject(IntPtr obj);
    [DllImport("gdi32.dll")] static extern bool BitBlt(IntPtr dst, int x, int y, int width, int height, IntPtr src, int srcX, int srcY, uint rop);
    [DllImport("user32.dll")] static extern IntPtr GetDC(IntPtr hwnd);
    [DllImport("user32.dll")] static extern int ReleaseDC(IntPtr hwnd, IntPtr dc);
    static readonly uint SRCCOPY = 0x00CC0020, CAPTUREBLT = 0x40000000, DIB_RGB_COLORS = 0;

    public static bool HasNonBlackPixels(byte[] bgra) {
        if (bgra == null) return false;
        for (int i = 0; i + 2 < bgra.Length; i += 4) {
            if (bgra[i] != 0 || bgra[i + 1] != 0 || bgra[i + 2] != 0) return true;
        }
        return false;
    }

    static RECT ValidateWindow(IntPtr hwnd, int expectedPid, string expectedTitle) {
        if (!IsWindow(hwnd) || !IsWindowVisible(hwnd)) throw new InvalidOperationException("Target Beta window is unavailable or hidden.");
        uint ownerPid; GetWindowThreadProcessId(hwnd, out ownerPid);
        if (ownerPid != expectedPid) throw new InvalidOperationException("HWND owner PID does not match the requested Beta PID.");
        StringBuilder title = new StringBuilder(512); GetWindowText(hwnd, title, title.Capacity);
        if (!String.Equals(title.ToString(), expectedTitle, StringComparison.Ordinal)) throw new InvalidOperationException("HWND title is not hs-script-beta.");
        RECT rect; if (!GetWindowRect(hwnd, out rect)) throw new InvalidOperationException("Cannot read Beta window bounds.");
        int width = rect.Right - rect.Left, height = rect.Bottom - rect.Top;
        if (width < 100 || height < 100 || width > 10000 || height > 10000) throw new InvalidOperationException("Beta window bounds are invalid.");
        return rect;
    }
    static RECT VisibleFrame(IntPtr hwnd, RECT fallback) {
        RECT frame; if (DwmGetWindowAttribute(hwnd, 9, out frame, Marshal.SizeOf(typeof(RECT))) == 0 && frame.Right > frame.Left && frame.Bottom > frame.Top) return frame;
        return fallback;
    }
    static bool HasUnobscuredScreenSurface(IntPtr hwnd, int expectedPid, RECT target, out string reason) {
        reason = "";
        bool reachedTarget = false, blocked = false;
        EnumWindows(delegate(IntPtr candidate, IntPtr state) {
            if (candidate == hwnd) { reachedTarget = true; return false; }
            if (!IsWindowVisible(candidate)) return true;
            uint pid; GetWindowThreadProcessId(candidate, out pid);
            if (pid == expectedPid) return true;
            RECT rect; if (!GetWindowRect(candidate, out rect)) return true;
            bool overlaps = rect.Left < target.Right && rect.Right > target.Left && rect.Top < target.Bottom && rect.Bottom > target.Top;
            if (overlaps) { blocked = true; return false; }
            return true;
        }, IntPtr.Zero);
        if (blocked) reason = "another application's window overlaps the Beta window";
        else if (!reachedTarget) reason = "the Beta window is missing from the desktop z-order";
        return reachedTarget && !blocked;
    }
    public static bool Capture(long handle, int expectedPid, string expectedTitle, string outputPath, bool screenFallback) {
        IntPtr hwnd = new IntPtr(handle);
        RECT rect = ValidateWindow(hwnd, expectedPid, expectedTitle), fullRect = rect;
        int width = rect.Right - rect.Left, height = rect.Bottom - rect.Top;
        BITMAPINFO info = new BITMAPINFO(); info.Header.Size = (uint)Marshal.SizeOf(typeof(BITMAPINFOHEADER));
        info.Header.Width = width; info.Header.Height = -height; info.Header.Planes = 1; info.Header.BitCount = 32;
        info.Header.Compression = 0; info.Header.ImageSize = (uint)(width * height * 4);
        IntPtr screen = GetDC(IntPtr.Zero), memory = IntPtr.Zero, dib = IntPtr.Zero, bits = IntPtr.Zero, previous = IntPtr.Zero;
        byte[] bgra = new byte[width * height * 4]; bool captured = false;
        try {
            memory = CreateCompatibleDC(screen);
            if (memory == IntPtr.Zero) throw new InvalidOperationException("Cannot create a window capture surface.");
            dib = CreateDIBSection(screen, ref info, DIB_RGB_COLORS, out bits, IntPtr.Zero, 0);
            if (dib == IntPtr.Zero || bits == IntPtr.Zero) throw new InvalidOperationException("Cannot allocate a window capture surface.");
            previous = SelectObject(memory, dib);
            if (previous == IntPtr.Zero) throw new InvalidOperationException("Cannot select the window capture surface.");
            if (screenFallback) {
                    string reason; rect = VisibleFrame(hwnd, ValidateWindow(hwnd, expectedPid, expectedTitle));
                    if (!HasUnobscuredScreenSurface(hwnd, expectedPid, rect, out reason)) throw new InvalidOperationException("PrintWindow failed and screen fallback is unsafe because " + reason + ".");
                rect = VisibleFrame(hwnd, ValidateWindow(hwnd, expectedPid, expectedTitle));
                int frameWidth = rect.Right - rect.Left, frameHeight = rect.Bottom - rect.Top;
                int offsetX = rect.Left - fullRect.Left, offsetY = rect.Top - fullRect.Top;
                captured = BitBlt(memory, offsetX, offsetY, frameWidth, frameHeight, screen, rect.Left, rect.Top, SRCCOPY | CAPTUREBLT);
                if (captured) {
                    byte[] fullPixels = new byte[width * height * 4]; Marshal.Copy(bits, fullPixels, 0, fullPixels.Length);
                    byte[] cropped = new byte[frameWidth * frameHeight * 4];
                    for (int y=0;y<frameHeight;y++) Buffer.BlockCopy(fullPixels, ((offsetY+y)*width+offsetX)*4, cropped, y*frameWidth*4, frameWidth*4);
                    bgra=cropped; width=frameWidth; height=frameHeight;
                    captured = HasNonBlackPixels(bgra);
                }
            } else {
                captured = PrintWindow(hwnd, memory, 2);
                if (captured) {
                    Marshal.Copy(bits, bgra, 0, bgra.Length);
                    captured = HasNonBlackPixels(bgra);
                }
            }
            if (!captured) return false;
        } finally {
            if (memory != IntPtr.Zero && previous != IntPtr.Zero) SelectObject(memory, previous);
            if (dib != IntPtr.Zero) DeleteObject(dib);
            if (memory != IntPtr.Zero) DeleteDC(memory);
            if (screen != IntPtr.Zero) ReleaseDC(IntPtr.Zero, screen);
        }
        WritePng(outputPath, width, height, bgra);
        return true;
    }
    static void WritePng(string path, int width, int height, byte[] bgra) {
        using (MemoryStream raw = new MemoryStream()) {
            for (int y = 0; y < height; y++) {
                raw.WriteByte(0);
                for (int x = 0; x < width; x++) { int i = (y * width + x) * 4; raw.WriteByte(bgra[i + 2]); raw.WriteByte(bgra[i + 1]); raw.WriteByte(bgra[i]); raw.WriteByte(255); }
            }
            byte[] pixels = raw.ToArray(), deflated;
            using (MemoryStream compressed = new MemoryStream()) { using (DeflateStream z = new DeflateStream(compressed, CompressionLevel.Optimal, true)) z.Write(pixels, 0, pixels.Length); deflated = compressed.ToArray(); }
            using (MemoryStream png = new MemoryStream()) {
                byte[] signature = new byte[] {137,80,78,71,13,10,26,10}; png.Write(signature,0,signature.Length);
                byte[] header = new byte[13]; Put32(header,0,(uint)width); Put32(header,4,(uint)height); header[8]=8; header[9]=6; Chunk(png,"IHDR",header);
                byte[] zlib = new byte[deflated.Length + 6]; zlib[0]=0x78; zlib[1]=0x9c; Buffer.BlockCopy(deflated,0,zlib,2,deflated.Length); Put32(zlib,zlib.Length-4,Adler32(pixels)); Chunk(png,"IDAT",zlib); Chunk(png,"IEND",new byte[0]);
                File.WriteAllBytes(path,png.ToArray());
            }
        }
    }
    static uint Adler32(byte[] data) { uint a=1,b=0; foreach(byte value in data) { a=(a+value)%65521; b=(b+a)%65521; } return (b<<16)|a; }
    static void Put32(byte[] output,int offset,uint value) { output[offset]=(byte)(value>>24); output[offset+1]=(byte)(value>>16); output[offset+2]=(byte)(value>>8); output[offset+3]=(byte)value; }
    static void Chunk(Stream output,string name,byte[] data) { byte[] len=new byte[4]; Put32(len,0,(uint)data.Length); output.Write(len,0,4); byte[] kind=Encoding.ASCII.GetBytes(name); output.Write(kind,0,4); output.Write(data,0,data.Length); uint crc=0xffffffff; foreach(byte b in kind) crc=Crc(crc,b); foreach(byte b in data) crc=Crc(crc,b); byte[] sum=new byte[4]; Put32(sum,0,~crc); output.Write(sum,0,4); }
    static uint Crc(uint crc,byte value) { crc^=value; for(int i=0;i<8;i++) crc=(crc&1)!=0 ? 0xedb88320^(crc>>1) : crc>>1; return crc; }
}
'@
    }
    return 'HsScriptBetaWindowCapture' -as [type]
}

function Invoke-HsScriptBetaCaptureWithFallback {
    param(
        [Parameter(Mandatory)][scriptblock]$PrintWindowCapture,
        [Parameter(Mandatory)][scriptblock]$ScreenFallbackCapture
    )
    if (& $PrintWindowCapture) { return 'PrintWindow' }
    if (& $ScreenFallbackCapture) { return 'UnobscuredScreenFallback' }
    throw 'PrintWindow failed and safe unobscured-screen capture was unavailable.'
}

function Capture-HsScriptBetaWindowNative {
    param(
        [Parameter(Mandatory)][long]$WindowHandle,
        [Parameter(Mandatory)][int]$ProcessId,
        [Parameter(Mandatory)][string]$WindowTitle,
        [Parameter(Mandatory)][string]$OutputPath
    )
    if ($WindowTitle -notin @('hs-script','hs-script-beta','hs-script-release-candidate')) { throw "Refusing unknown channel window title: $WindowTitle" }
    Initialize-HsScriptBetaArchiveSupport
    $captureType = Get-HsScriptBetaWindowCaptureType
    $fullOutput = [System.IO.Path]::GetFullPath($OutputPath)
    $parent = Split-Path -Parent $fullOutput
    if (-not (Test-Path -LiteralPath $parent -PathType Container)) { throw "Screenshot output directory does not exist: $parent" }
    $stagingOutput = Join-Path $parent ('.' + [System.IO.Path]::GetFileName($fullOutput) + '.' + [guid]::NewGuid().ToString('N') + '.capture.tmp.png')
    try {
        $primary = { [HsScriptBetaWindowCapture]::Capture($WindowHandle, $ProcessId, $WindowTitle, $stagingOutput, $false) }.GetNewClosure()
        $fallback = { [HsScriptBetaWindowCapture]::Capture($WindowHandle, $ProcessId, $WindowTitle, $stagingOutput, $true) }.GetNewClosure()
        $null = Invoke-HsScriptBetaCaptureWithFallback -PrintWindowCapture $primary -ScreenFallbackCapture $fallback
        if (-not (Test-Path -LiteralPath $stagingOutput -PathType Leaf) -or (Get-Item -LiteralPath $stagingOutput).Length -le 0) {
            throw "Window capture did not write a screenshot: $fullOutput"
        }
        Move-Item -LiteralPath $stagingOutput -Destination $fullOutput -Force
    } finally {
        if (Test-Path -LiteralPath $stagingOutput -PathType Leaf) { Remove-Item -LiteralPath $stagingOutput -Force }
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
    if ($WindowTitle -notin @('hs-script','hs-script-beta','hs-script-release-candidate')) { throw "Refusing unexpected window title: $WindowTitle" }
    if ($null -eq $CaptureProvider) {
        $null = Capture-HsScriptBetaWindowNative -WindowHandle $WindowHandle -ProcessId $ProcessId -WindowTitle $WindowTitle -OutputPath $OutputPath
    } else {
        $null = & $CaptureProvider $WindowHandle $ProcessId $WindowTitle $OutputPath
    }
    $path = [System.IO.Path]::GetFullPath($OutputPath)
    if (-not (Test-Path -LiteralPath $path -PathType Leaf) -or (Get-Item -LiteralPath $path).Length -le 0) {
        throw "Screenshot provider did not write the requested file: $path"
    }
    return $path
}

Export-ModuleMember -Function Initialize-HsScriptBetaArchiveSupport, Get-HsScriptBetaWindowCaptureType, Assert-HsScriptBetaBuildIdentity, Get-HsScriptBetaCommandLineStatus, Assert-HsScriptBetaAcknowledgement, Invoke-HsScriptBetaCaptureWithFallback, Invoke-HsScriptBetaWindowCapture
